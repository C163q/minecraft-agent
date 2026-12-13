package mcagent;

import java.nio.file.Path;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.ToIntFunction;

/** A block advances one fixed tick at a time alongside every other retained block. */
final class InputQueue {
    private static final int MAX_ENTRIES_PER_TICK = 4096;
    static final List<String> EVENT_NAMES = List.of("Hurt", "HpLost", "Death", "CollideX", "CollideZ",
        "BlockBroken", "LeftGround", "ScreenOpened", "DamageBlocked", "BlockInteracted", "Resolved");
    record Call(long id, String name, int line, String file) {}
    record Origin(String event, long block, int line, List<Call> call_stack, String resolved_id) {}
    record ListenerState(String event, long block, int line, String state, List<Call> call_stack, String resolved_id) {}
    record ActiveCall(long block, List<Call> call_stack, Integer last_line, String next, Integer next_line, String async_id) {}
    record Entry(long block, int line, String file, String source, String remaining_ticks, Origin listener, List<Call> call_stack, String async_id) {}

    static class ValueFailure extends RuntimeException {
        private final long block;
        private final String file;
        private final int line;
        private final List<Call> callStack;

        private ValueFailure(long block, String file, int line, List<Call> callStack, String message) {
            super("block " + block + ": " + location(file, line) + ": " + message
                + (callStack == null ? "" : "; call stack " + String.join(" -> ",
                    callStack.stream().map(c -> "$" + c.name + " at " + location(c.file, c.line)).toList())));
            this.block = block;
            this.file = file;
            this.line = line;
            this.callStack = callStack == null ? List.of() : callStack;
        }

        long block() { return block; }
        String file() { return file; }
        int line() { return line; }
        List<Call> call_stack() { return callStack; }
    }

    static final class FunctionLimit extends ValueFailure {
        private FunctionLimit(long block, Run run, List<Call> stack, String limit) {
            super(block, run.file, run.line, stack, limit + " entering $" + run.call);
        }
    }

    private static final class InvalidRun extends IllegalArgumentException {
        InvalidRun(String file, int line, RuntimeException cause) {
            super(location(file, line) + ": " + cause.getMessage(), cause);
        }
    }

    private static final class Listener {
        final long order;
        final Frame owner;
        final Origin origin;
        final List<Run> body;
        final ScriptValues.Scope captured;
        final String binding;
        boolean handling;

        Listener(long order, Frame owner, Run run, String resolvedId) {
            this.order = order;
            this.owner = owner;
            this.origin = new Origin(run.event, owner.block.submission.id, run.line, owner.stack, resolvedId);
            this.body = run.body;
            this.captured = owner.scope.child();
            this.binding = run.values.binding();
        }
    }
    record Tick(Set<String> held, MouseDispatch.Actions mouse, int line, MouseDispatch.Prepared prepared) {}
    enum CaptureKind { SHOT, BEGIN, END }
    /** Recording intervals use unsigned long bits, like the queue's input durations. */
    record CaptureAction(CaptureKind kind, Path path, long interval) {}
    private record Capture(CaptureKind kind, Path literal, InputValues.Capture operands) {}

    private sealed interface Flow permits Choice, Loop, Jump {}
    private record Branch(int line, JsonElement expr, List<Run> body) {}
    private record Choice(List<Branch> branches) implements Flow {}
    /** A null binding denotes a WHILE. */
    private record Loop(JsonElement expr, String binding, List<Run> body) implements Flow {}
    private enum Jump implements Flow { BREAK, CONTINUE }

    private record Run(int line, String file, String source, long ticks, Set<String> legacyHeld,
                       Map<String,String> keys, MouseDispatch.Actions mouse,
                       boolean waitMouse, boolean clear, boolean pause, String event, List<Run> body,
                       boolean clearListeners, Capture capture, String call, boolean async, boolean returned, InputValues values,
                       Flow flow) {}

    private record RunDecoder(Set<String> knownKeys, boolean incremental, Map<String,List<String>> params) {
        List<Run> readAll(JsonArray rows, boolean inHandler, boolean inLoop) {
            var runs = new ArrayList<Run>(rows.size());
            for (var row : rows) runs.add(read(row.getAsJsonObject(), inHandler, inLoop));
            return List.copyOf(runs);
        }

        private Run read(JsonObject json, boolean inHandler, boolean inLoop) {
            int line = json.get("line").getAsInt();
            if (line < 1) throw new IllegalArgumentException("invalid source line");
            String file = json.has("file") ? ScriptValues.string(json.get("file")) : null;
            try {
                long ticks = Long.parseUnsignedLong(json.get("ticks").getAsString());
                boolean wait = flag(json, "wait_mouse"), clear = flag(json, "clear"), pause = flag(json, "pause");
                int controls = (wait ? 1 : 0) + (clear ? 1 : 0) + (pause ? 1 : 0);
                String event = json.has("event") ? json.get("event").getAsString() : null;
                List<Run> body = List.of();
                if (event != null) {
                    if (inHandler || !EVENT_NAMES.contains(event))
                        throw new IllegalArgumentException("invalid listener declaration");
                    body = readAll(json.getAsJsonArray("body"), true, false);
                    controls++;
                }
                String call = null;
                if (json.has("call")) {
                    var target = json.get("call");
                    if (!target.isJsonPrimitive() || !target.getAsJsonPrimitive().isString())
                        throw new IllegalArgumentException("expected a function name");
                    call = target.getAsString();
                    if (!params.containsKey(call)) throw new IllegalArgumentException("undefined function $" + call);
                    controls++;
                }
                boolean async = json.has("async");
                if (async && (call == null || !json.get("async").isJsonPrimitive() ||
                        !json.getAsJsonPrimitive("async").isBoolean() || !json.get("async").getAsBoolean()))
                    throw new IllegalArgumentException("expected async: true on a function call");
                boolean returned = json.has("return");
                if (returned) {
                    var value = json.get("return");
                    if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isBoolean() || !value.getAsBoolean())
                        throw new IllegalArgumentException("expected return: true");
                }
                if (returned) controls++;
                boolean clearListeners = flag(json, "clear_listeners");
                var capture = readCapture(json);
                if (clearListeners) controls++;
                if (capture != null) controls++;
                Flow flow = null;
                if (json.has("flow")) {
                    if (!incremental) throw new IllegalArgumentException("flow requires queue_version 1");
                    if (json.has("v")) throw new IllegalArgumentException("unexpected value operands on flow");
                    flow = readFlow(json.getAsJsonObject("flow"), line, file, inHandler, inLoop);
                    controls++;
                }
                var values = json.has("record_op") ? InputValues.NONE
                    : InputValues.read(json.getAsJsonObject("v"), event, call, returned);
                if (call != null && values.args().size() != params.get(call).size())
                    throw new IllegalArgumentException("$" + call + " expects " + params.get(call).size() + " arguments");
                if ((values.assignment() && call == null) || values.op().equals("print")) controls++;
                if (controls != (ticks == 0 ? 1 : 0)) throw new IllegalArgumentException("invalid control duration");
                if (!incremental && (pause || call != null || returned || json.has("key_actions") || json.has("v")))
                    throw new IllegalArgumentException("incremental actions require queue_version 1");
                var held = names(json, "held", knownKeys);
                var actions = new TreeMap<String,String>();
                if (json.has("key_actions")) json.getAsJsonObject("key_actions").entrySet().forEach(e -> {
                    String name = e.getKey(), action = e.getValue().getAsString();
                    if (!knownKeys.contains(name)) throw new IllegalArgumentException("unresolved key " + name);
                    if (!Set.of("temporary", "press", "release").contains(action))
                        throw new IllegalArgumentException("unknown key action " + action);
                    actions.put(name, action);
                });
                var mouse = MouseDispatch.Actions.read(json);
                boolean hasStaticInput = !actions.isEmpty() || !mouse.moves().isEmpty() || !mouse.buttons().isEmpty();
                if (ticks != 1 && (hasStaticInput || values.input() || values.delay()))
                    throw new IllegalArgumentException("input actions require one tick");
                if (hasStaticInput && (values.input() || values.delay()))
                    throw new IllegalArgumentException("cannot combine static and dynamic inputs in the same entry");
                String source;
                if (json.has("source")) source = json.get("source").getAsString();
                else if (clear) source = "CLEAR";
                else if (wait) source = "WaitMouseMove()";
                else if (pause) source = "PAUSE";
                else if (call != null) source = "$" + call + "()";
                else if (returned) source = "RETURN";
                else if (!incremental) source = "legacy input, held " + held;
                else source = "input at line " + line;
                return new Run(line, file, source, ticks, incremental ? null : held, actions, mouse, wait, clear, pause,
                    event, body, clearListeners, capture, call, async, returned, values, flow);
            } catch (InvalidRun error) {
                throw error;
            } catch (RuntimeException error) {
                throw new InvalidRun(file, line, error);
            }
        }

        private Capture readCapture(JsonObject json) {
            if (!json.has("record_op")) {
                if (!json.has("screenshot")) return null;
                Path path = Path.of(ScriptValues.string(json.get("screenshot")));
                if (!path.isAbsolute()) throw new IllegalArgumentException("expected absolute screenshot path");
                return new Capture(CaptureKind.SHOT, path, null);
            }
            if (!incremental) throw new IllegalArgumentException("capture operations require queue_version 1");
            if (json.has("screenshot")) throw new IllegalArgumentException("unexpected legacy screenshot path");
            String operation = ScriptValues.string(json.get("record_op"));
            var kind = switch (operation) {
                case "shot" -> CaptureKind.SHOT;
                case "begin" -> CaptureKind.BEGIN;
                case "end" -> CaptureKind.END;
                default -> throw new IllegalArgumentException("unknown capture operation " + operation);
            };
            if (kind == CaptureKind.END) {
                if (json.has("v") || json.has("cwd")) throw new IllegalArgumentException("unexpected EndRecord operands");
                return new Capture(kind, null, null);
            }
            return new Capture(kind, null,
                InputValues.Capture.read(json.getAsJsonObject("v"), json.get("cwd"), kind == CaptureKind.BEGIN));
        }

        private Flow readFlow(JsonObject flow, int line, String file, boolean inHandler, boolean inLoop) {
            String op = ScriptValues.string(flow.get("op"));
            return switch (op) {
                case "if" -> {
                    requireFields(flow, Set.of("op", "branches"));
                    var rows = flow.getAsJsonArray("branches");
                    if (rows.isEmpty()) throw new IllegalArgumentException("missing IF branch");
                    var branches = new ArrayList<Branch>();
                    for (int i = 0; i < rows.size(); i++) {
                        var row = rows.get(i).getAsJsonObject();
                        int branchLine = row.get("line").getAsInt();
                        if (branchLine < 1 || (i == 0 && branchLine != line))
                            throw new IllegalArgumentException("invalid branch source line");
                        try {
                            var expr = row.get("expr");
                            requireFields(row, expr == null ? Set.of("line", "body") : Set.of("line", "expr", "body"));
                            if (expr != null) ScriptValues.constant(expr).ifPresent(ScriptValues::bool);
                            else if (i == 0 || i != rows.size() - 1)
                                throw new IllegalArgumentException("ELSE must follow the last condition");
                            branches.add(new Branch(branchLine, expr, readAll(row.getAsJsonArray("body"), inHandler, inLoop)));
                        } catch (InvalidRun error) {
                            throw error;
                        } catch (RuntimeException error) {
                            throw new InvalidRun(file, branchLine, error);
                        }
                    }
                    yield new Choice(List.copyOf(branches));
                }
                case "while", "for" -> {
                    boolean forEach = op.equals("for");
                    requireFields(flow, forEach ? Set.of("op", "name", "expr", "body") : Set.of("op", "expr", "body"));
                    var expr = flow.get("expr");
                    var constant = ScriptValues.constant(expr);
                    if (forEach) constant.ifPresent(ScriptValues::iteration);
                    else constant.ifPresent(ScriptValues::bool);
                    var binding = forEach ? ScriptValues.name(flow.get("name")) : null;
                    yield new Loop(expr, binding, readAll(flow.getAsJsonArray("body"), inHandler, true));
                }
                case "break", "continue" -> {
                    requireFields(flow, Set.of("op"));
                    if (!inLoop) throw new IllegalArgumentException(op + " requires an enclosing loop");
                    yield op.equals("break") ? Jump.BREAK : Jump.CONTINUE;
                }
                default -> throw new IllegalArgumentException("unknown flow operation " + op);
            };
        }

        private static void requireFields(JsonObject object, Set<String> fields) {
            if (!object.keySet().equals(fields)) throw new IllegalArgumentException("invalid flow operands");
        }

        private static boolean flag(JsonObject obj, String name) {
            return obj.has(name) && obj.get(name).getAsBoolean();
        }
    }

    private static String location(String file, int line) {
        return (file == null ? "" : file + ": ") + "line " + line;
    }

    private static Set<String> names(JsonObject json, String field, Set<String> knownKeys) {
        var result = new TreeSet<String>();
        for (var key : json.getAsJsonArray(field)) {
            String name = key.getAsString();
            if (!knownKeys.contains(name)) throw new IllegalArgumentException("unresolved key " + name);
            result.add(name);
        }
        return result;
    }

    /** The entry and all of its event handlers share definitions and a zero-tick budget. */
    private static final class Submission {
        final Map<String,List<Run>> functions = new HashMap<>();
        final Map<String,List<String>> params = new HashMap<>();
        // Java null marks a running call. JsonNull is a completed script value.
        final Map<String,JsonElement> jobs = new HashMap<>();
        long id, budgetTick;
        int entries;
        boolean recordingEndedAtStop;

        boolean chargeEntry(long tick) {
            if (budgetTick != tick) {
                budgetTick = tick;
                entries = 0;
            }
            return ++entries <= MAX_ENTRIES_PER_TICK;
        }
    }

    private record ReturnAssignment(Frame caller, Run run, Consumer<JsonElement> write) {}

    private enum FrameKind { ROOT, FUNCTION, BRANCH, ITERATION }

    private static final class Frame {
        final Block block;
        final Frame parent; // Enclosing scope, caller, or listener registration frame.
        final FrameKind kind;
        final List<Call> stack;
        final List<Run> code;
        final ScriptValues.Scope scope;
        final ReturnAssignment destination;
        int pc;
        Integer lastLine;
        long remaining;
        boolean registeredListener;
        boolean waitStarted;
        Iterator<JsonElement> items; // Present while this frame is suspended at a FOR head.

        Frame(Block block, Frame parent, FrameKind kind, List<Call> stack, List<Run> code, ScriptValues.Scope scope,
              ReturnAssignment destination) {
            this.block = block;
            this.parent = parent;
            this.kind = kind;
            this.stack = stack;
            this.code = code;
            this.scope = scope;
            this.destination = destination;
            loadRemaining();
        }

        Run head() { return pc == code.size() ? null : code.get(pc); }

        void next() {
            lastLine = head().line;
            pc++;
            items = null;
            loadRemaining();
        }

        private void loadRemaining() {
            remaining = pc == code.size() ? 0 : code.get(pc).ticks;
            waitStarted = false;
        }

        boolean descendsFrom(Frame ancestor) {
            for (Frame f = this; f != null; f = f.parent)
                if (f == ancestor) return true;
            return false;
        }

        boolean local() { return kind == FrameKind.BRANCH || kind == FrameKind.ITERATION; }

        Frame activation() {
            Frame frame = this;
            while (frame.local()) frame = frame.parent;
            return frame;
        }

        Frame iteration() {
            Frame frame = this;
            while (frame.kind != FrameKind.ITERATION) frame = frame.parent;
            return frame;
        }

        int previewStart() {
            return items != null && !items.hasNext() ? pc + 1 : pc;
        }
    }

    static final class Block {
        final Submission submission;
        final Set<String> legacyFinal;
        final Listener listener;
        final ArrayDeque<Frame> frames = new ArrayDeque<>();
        final boolean onlyClearsListeners;
        long id, observation, group;
        boolean detached;
        final String asyncId;

        boolean asyncRoot() { return asyncId != null && listener == null; }
        boolean entry() { return asyncId == null && listener == null; }

        private Block(Submission submission, Set<String> legacyFinal, Listener listener, List<Run> body,
                      ScriptValues.Scope scope) {
            this(submission, legacyFinal, listener, body, scope,
                listener == null ? null : listener.owner.block.asyncId, listener == null ? null : listener.owner.stack);
        }

        private Block(Submission submission, Set<String> legacyFinal, Listener listener, List<Run> body,
                      ScriptValues.Scope scope, String asyncId, List<Call> stack) {
            this.asyncId = asyncId;
            this.submission = submission;
            this.legacyFinal = legacyFinal;
            this.listener = listener;
            var owner = listener == null ? null : listener.owner;
            frames.push(new Frame(this, owner, FrameKind.ROOT, stack, body, scope, null));
            onlyClearsListeners = !body.isEmpty() && body.stream().allMatch(Run::clearListeners);
        }

        Frame current() { return frames.getFirst(); }

        static Block read(JsonObject json, Set<String> knownKeys) {
            boolean incremental = json.has("queue_version");
            if (incremental && !"1".equals(json.get("queue_version").getAsString()))
                throw new IllegalArgumentException("unsupported queue_version");
            var finalKeys = names(json, "persistent", knownKeys);
            var submission = new Submission();
            var definitions = json.has("functions") ? json.getAsJsonObject("functions") : new JsonObject();
            if (!incremental && (json.has("functions") || json.has("params") || json.has("checks")))
                throw new IllegalArgumentException("functions require queue_version 1");
            for (var name : definitions.keySet()) {
                if (!name.matches("[A-Za-z_][A-Za-z0-9_]*"))
                    throw new IllegalArgumentException("invalid function name $" + name);
                submission.params.put(name, List.of());
            }
            if (json.has("params")) for (var entry : json.getAsJsonObject("params").entrySet()) {
                var name = entry.getKey();
                if (!submission.params.containsKey(name))
                    throw new IllegalArgumentException("undefined function $" + name + " in parameter definitions");
                var parameters = new LinkedHashSet<String>();
                for (var value : entry.getValue().getAsJsonArray()) {
                    String parameter = ScriptValues.name(value);
                    if (!parameters.add(parameter))
                        throw new IllegalArgumentException("duplicate parameter $" + parameter + " of $" + name);
                }
                submission.params.put(name, List.copyOf(parameters));
            }
            var decoder = new RunDecoder(knownKeys, incremental, submission.params);
            for (var entry : definitions.entrySet()) {
                var code = decoder.readAll(entry.getValue().getAsJsonArray(), false, false);
                submission.functions.put(entry.getKey(), code);
            }
            if (json.has("checks")) for (var rows : json.getAsJsonArray("checks"))
                decoder.readAll(rows.getAsJsonArray(), false, false);
            var body = decoder.readAll(json.getAsJsonArray("runs"), false, false);
            return new Block(submission, incremental ? null : finalKeys, null, body, new ScriptValues.Scope());
        }
    }

    private static final Comparator<Block> CONTROL_ORDER = Comparator.comparingLong((Block b) -> b.group).reversed()
        .thenComparingLong(b -> b.listener == null ? 0 : b.listener.order);

    private final SequencedSet<Block> blocks = new LinkedHashSet<>();
    private final TreeSet<String> persistent = new TreeSet<>();
    private final String asyncIdPrefix = UUID.randomUUID() + "/";
    private long lastId, lastRegistration, lastCall, lastGroup, tick;
    private final List<Listener> listeners = new ArrayList<>();
    private final List<Block> pending = new ArrayList<>();
    private List<Origin> pauseListeners = List.of();
    private final List<CaptureAction> captureActions = new ArrayList<>();
    private boolean recordingActive;
    private record VideoStart(Frame frame, Run run) {}
    private VideoStart videoStart;

    void videoStarted() { videoStart = null; }

    ValueFailure videoStartFailed(String message) {
        var start = Objects.requireNonNull(videoStart);
        videoStart = null;
        recordingActive = false;
        suspendedBoundary = null;
        return fail(start.frame, start.run, new IllegalArgumentException(message));
    }
    private Boundary suspendedBoundary;

    // Use the first handler block ID to identify all handlers of one observed notification.
    // Zero denotes a notification for which no listener was eligible.
    long observe(String event) {
        return observe(event, null, null);
    }

    long observe(String event, JsonObject fields, EventJournal journal) {
        return observe(event, null, fields, journal);
    }

    private long observe(String event, String resolvedId, JsonObject fields, EventJournal journal) {
        var accepted = journal != null && journal.isOpen() ? new ArrayList<Origin>() : null;
        long observation = 0;
        for (var listener : listeners) {
            if (listener.handling || !listener.origin.event.equals(event)
                    || !Objects.equals(listener.origin.resolved_id, resolvedId)) continue;
            var block = handler(listener, fields);
            if (observation == 0) observation = block.id;
            block.observation = observation;
            pending.add(block);
            if (accepted != null) accepted.add(listener.origin);
        }
        if (accepted != null && !accepted.isEmpty()) journal.record(event, fields, accepted);
        return observation;
    }

    private Block handler(Listener listener, JsonObject fields) {
        listener.handling = true;
        var scope = listener.captured.child();
        if (listener.binding != null) {
            var snapshot = fields == null ? new JsonObject() : fields.deepCopy();
            snapshot.addProperty("event", listener.origin.event);
            if (listener.origin.resolved_id != null) scope.bindCompletion(listener.binding, snapshot);
            else scope.declare(listener.binding, snapshot, true);
        }
        var block = new Block(listener.owner.block.submission, null, listener, listener.body, scope);
        block.id = ++lastId;
        return block;
    }

    private static JsonObject resultFields(String id, JsonElement value) {
        var fields = new JsonObject();
        fields.addProperty("id", id);
        fields.add("value", value);
        return fields;
    }

    private void deliverLate(Listener listener, JsonElement value, Boundary boundary) {
        var fields = resultFields(listener.origin.resolved_id, value);
        var block = handler(listener, fields);
        block.observation = block.id;
        block.group = ++lastGroup;
        blocks.add(block);
        if (boundary.journal != null && boundary.journal.isOpen())
            boundary.journal.record("Resolved", fields, List.of(listener.origin));
        boundary.work.addFirst(listener.owner.block);
        boundary.work.addFirst(block);
    }

    /** Called at observation time, before the new handlers have entered the tick queue. */
    boolean foregroundObserved(long observation) {
        return pending.stream().anyMatch(b -> b.observation == observation && b.submission == foreground);
    }

    boolean hasObservation(long observation) {
        return pending.stream().anyMatch(b -> b.observation == observation)
            || blocks.stream().anyMatch(b -> b.observation == observation);
    }

    /** A respawn may replace the dimension before this death can finish dispatching. */
    void retainObservation(long observation) {
        blocks.removeIf(b -> b.observation != observation);
        pending.removeIf(b -> b.observation != observation);
        if (completingForeground != null && completingForeground.observation != observation) completingForeground = null;
        for (var block : blocks) detachAfterRespawn(block);
        for (var block : pending) detachAfterRespawn(block);
        listeners.clear();
        persistent.clear();
    }

    private static void detachAfterRespawn(Block handler) {
        handler.detached = true;
        // Only the death handlers cross dimensions. Their captured IDs refer to the previous world.
        handler.submission.jobs.clear();
    }

    private boolean hasDetachedForeground() {
        return blocks.stream().anyMatch(b -> b.detached && b.submission == foreground);
    }

    boolean hasObserved() { return !pending.isEmpty(); }

    // An event can arrive mid-tick. Enlist its block only after the dispatched tick advances.
    private void activateObserved() {
        if (pending.isEmpty()) return;
        long group = ++lastGroup;
        for (var block : pending) block.group = group;
        pending.sort(Comparator.comparingLong(block -> block.listener.order));
        blocks.addAll(pending);
        pending.clear();
    }

    List<ListenerState> listeners() {
        return listeners.stream().map(l -> new ListenerState(l.origin.event, l.origin.block,
            l.origin.line, l.handling ? "handling" : "ready", l.origin.call_stack, l.origin.resolved_id)).toList();
    }

    List<Origin> pauseListeners() { return pauseListeners; }

    List<CaptureAction> takeCaptureActions() {
        var actions = List.copyOf(captureActions);
        captureActions.clear();
        return actions;
    }

    boolean autoEndRecording() {
        // Finishing playback releases the continuation kept for an intermediate capture.
        suspendedBoundary = null;
        if (!recordingActive) return false;
        recordingActive = false;
        for (var block : blocks) block.submission.recordingEndedAtStop = true;
        for (var block : pending) block.submission.recordingEndedAtStop = true;
        for (var listener : listeners) listener.owner.block.submission.recordingEndedAtStop = true;
        return true;
    }
    /** Its END stops playback. After that END, older blocks can continue in free play. */
    private Submission foreground;
    // A handler that CLEARs the foreground finishes its own work before reporting END.
    private Block completingForeground;
    private JsonElement returnValue;

    private void forgetForeground() {
        foreground = null;
        completingForeground = null;
    }

    boolean isEmpty() { return blocks.isEmpty(); }
    Set<String> persistent() { return Set.copyOf(persistent); }

    long submit(Block block) {
        if (!blocks.isEmpty()) {
            boolean startsWithClear = block.current().head() != null && block.current().head().clear;
            if (block.legacyFinal != null || (!startsWithClear && blocks.stream().anyMatch(b -> b.legacyFinal != null)))
                throw new IllegalStateException("legacy keyboard targets cannot merge with a retained queue; use a queue-capable client with CLEAR");
        }
        suspendedBoundary = null;
        activateObserved();
        block.id = ++lastId;
        block.submission.id = block.id;
        block.group = ++lastGroup;
        blocks.add(block);
        foreground = block.submission;
        completingForeground = null;
        returnValue = null;
        return block.id;
    }

    void reset() {
        blocks.clear();
        listeners.clear();
        pending.clear();
        captureActions.clear();
        videoStart = null;
        recordingActive = false;
        suspendedBoundary = null;
        pauseListeners = List.of();
        persistent.clear();
        forgetForeground();
        returnValue = null;
    }

    /** Java null means that the current submission has not explicitly returned a value. */
    JsonElement takeReturnValue() {
        var result = returnValue;
        returnValue = null;
        return result;
    }

    /** A newer submission runs its leading CLEAR first. Observations in one batch run in registration order. */
    String controls(BooleanSupplier moving, Runnable clearMoves) {
        return controls(moving, clearMoves, ignored -> {});
    }

    String controls(BooleanSupplier moving, Runnable clearMoves, Consumer<String> print) {
        return controls(moving, clearMoves, print, null);
    }

    String controls(BooleanSupplier moving, Runnable clearMoves, Consumer<String> print, EventJournal journal) {
        if (suspendedBoundary == null && !blocks.isEmpty()) {
            var newest = blocks.getLast();
            if (newest.submission == foreground && newest.entry() && newest.onlyClearsListeners && pending.isEmpty()) {
                listeners.clear();
                blocks.removeLast();
                forgetForeground();
                pauseListeners = List.of();
                return "end";
            }
        }
        var boundary = suspendedBoundary;
        if (boundary == null) {
            boundary = new Boundary(journal);
        } else {
            suspendedBoundary = null;
            boundary.capture = false;
            runWork(boundary, moving, clearMoves, print);
        }
        while (!boundary.capture) {
            var prepared = new HashSet<Submission>();
            if (!pending.isEmpty()) prepareNotifications(null, boundary, moving, clearMoves, print);
            var order = new ArrayList<>(blocks);
            order.sort(CONTROL_ORDER);
            for (var block : order) {
                if (boundary.capture) break;
                if (!blocks.contains(block) || boundary.visited.contains(block)) continue;
                if (!block.submission.jobs.isEmpty() && prepared.add(block.submission))
                    prepareNotifications(block.submission, boundary, moving, clearMoves, print);
                if (boundary.capture) break;
                if (!boundary.visited.contains(block)) {
                    boundary.work.add(block);
                    runWork(boundary, moving, clearMoves, print);
                }
                if (!pending.isEmpty()) prepareNotifications(null, boundary, moving, clearMoves, print);
            }
            if (!boundary.revisit || boundary.capture) break;
            boundary.revisit = false;
            boundary.visited.clear();
        }
        pauseListeners = boundary.paused.stream().map(b -> b.listener).filter(Objects::nonNull)
            .sorted(Comparator.comparingLong(l -> l.order)).map(l -> l.origin).toList();
        if (boundary.capture) {
            suspendedBoundary = boundary;
            return "capture";
        }
        if (completingForeground != null && !blocks.contains(completingForeground)) {
            forgetForeground();
            boundary.end = true;
        }
        if (!boundary.paused.isEmpty()) return "pause";
        return boundary.end ? "end" : null;
    }

    /**
     * Advance watched calls whose next instruction can run now. Discover independent completions before
     * dispatching their handlers together with game observations, in registration order. If one watched
     * call itself observes another, its handler gets the same opportunity before its own scope exits.
     * A new submission still executes its controls before any unrelated retained submission.
     */
    private void prepareNotifications(Submission submission, Boundary boundary, BooleanSupplier moving,
                                      Runnable clearMoves, Consumer<String> print) {
        while (!boundary.capture) {
            var watched = new HashSet<String>();
            for (var listener : listeners)
                if (!listener.handling && listener.origin.resolved_id != null) watched.add(listener.origin.resolved_id);
            var due = new HashMap<String,Block>();
            for (var block : blocks) {
                if (!block.asyncRoot() || submission != null && block.submission != submission
                        || boundary.visited.contains(block) || boundary.paused.contains(block)
                        || !watched.contains(block.asyncId)) continue;
                var head = block.current().head();
                if (head == null || head.ticks == 0 && !(head.waitMouse && moving.getAsBoolean()))
                    due.put(block.asyncId, block);
            }
            var blocked = new HashSet<Block>();
            for (var listener : listeners)
                if (!listener.handling && due.containsKey(listener.origin.resolved_id)) blocked.add(listener.owner.block);
            var handlers = new ArrayList<>(pending);
            for (var block : blocks)
                if (block.listener != null && !boundary.visited.contains(block)
                        && due.containsKey(block.listener.owner.block.asyncId)) handlers.add(block);
            for (var handler : handlers) blocked.add(handler.listener.owner.block);

            var ready = due.values().stream().filter(b -> !blocked.contains(b))
                .sorted(Comparator.comparingLong(b -> b.id)).toList();
            if (!ready.isEmpty()) {
                boundary.work.addAll(ready);
                runWork(boundary, moving, clearMoves, print);
                continue;
            }
            if (handlers.isEmpty()) return;
            activateObserved();
            handlers.sort(CONTROL_ORDER);
            boundary.work.addAll(handlers);
            runWork(boundary, moving, clearMoves, print);
        }
    }

    // Child startup and late registration prepend their continuations to the current work. EndRecord
    // leaves that work queued until playback finishes writing the file and resumes the same boundary.
    private void runWork(Boundary boundary, BooleanSupplier moving, Runnable clearMoves, Consumer<String> print) {
        while (!boundary.work.isEmpty() && !boundary.capture) {
            var block = boundary.work.removeFirst();
            boundary.visited.add(block);
            if (blocks.contains(block) && !boundary.paused.contains(block))
                execute(block, boundary, moving, clearMoves, print);
        }
    }

    private static final class Boundary {
        final EventJournal journal;
        final ArrayDeque<Block> work = new ArrayDeque<>();
        final Set<Block> visited = new HashSet<>();

        final Set<Block> paused = new HashSet<>();
        final Set<Frame> deferExit = new HashSet<>();
        boolean end, revisit, capture;

        Boundary(EventJournal journal) { this.journal = journal; }

        void pause(Block block) {
            paused.add(block);
            if (block.listener != null)
                for (Frame f = block.listener.owner; f != null; f = f.parent) deferExit.add(f);
        }

        boolean defersHandlerReturn(Frame target) {
            for (var block : paused) {
                if (block.listener == null) continue;
                var registration = block.listener.owner;
                if (registration.local() && registration.descendsFrom(target)) return true;
            }
            return false;
        }
    }

    private void execute(Block block, Boundary boundary, BooleanSupplier moving, Runnable clearMoves,
                         Consumer<String> print) {
        while (!boundary.capture) {
            var frame = block.current();
            var run = frame.head();
            if (run == null) {
                // The natural END of the entry keeps observed handlers, so it cannot cancel a PAUSE.
                if ((frame.parent != null || block.asyncRoot()) && boundary.deferExit.contains(frame)) return;
                if (!leave(block, frame, false, null, boundary)) return;
                continue;
            }
            if (run.ticks != 0 || (run.waitMouse && moving.getAsBoolean())) return;
            Frame exit = null;
            if (run.returned) {
                exit = frame.activation();
                if (exit.kind == FrameKind.ROOT && block.listener != null && !block.detached) {
                    var owner = block.listener.owner.activation();
                    if ((owner.parent == null || blocks.contains(owner.block)) && boundary.defersHandlerReturn(owner))
                        return;
                }
            } else if (run.flow instanceof Jump) exit = frame.iteration();
            if (exit != null && boundary.deferExit.contains(exit)) return;
            try {
                if (run.flow instanceof Loop loop) {
                    iterate(frame, run, loop);
                    continue;
                }
                frame.next();
                if (run.flow instanceof Choice choice) choose(frame, run, choice);
                else if (run.flow instanceof Jump jump) {
                    unwindTo(block, exit);
                    popFrame(block);
                    if (jump == Jump.BREAK) {
                        exit.parent.next();
                        exit.parent.lastLine = run.line;
                    }
                } else if (run.call != null) {
                    var child = enter(block, frame, run);
                    if (child != null) {
                        boundary.work.addFirst(block);
                        boundary.work.addFirst(child);
                        return;
                    }
                } else if (run.returned) {
                    var value = run.values.expr() == null ? null : ScriptValues.evaluate(run.values.expr(), frame.scope);
                    unwindTo(block, exit);
                    if (block.listener != null && exit.kind == FrameKind.ROOT) {
                        returnFromHandler(block, value, boundary);
                        return;
                    }
                    if (!leave(block, exit, true, value, boundary)) return;
                } else if (run.values.assignment()) {
                    var destination = assignment(frame, run);
                    destination.write.accept(ScriptValues.evaluate(run.values.expr(), frame.scope));
                } else if (run.values.op().equals("print")) {
                    print.accept(ScriptValues.format(run.values.format(), run.values.evaluateArgs(frame.scope)));
                } else if (run.event != null) {
                    frame.registeredListener = true;
                    String id = null;
                    if (run.event.equals("Resolved")) {
                        id = ScriptValues.string(ScriptValues.evaluate(run.values.expr(), frame.scope));
                        if (!block.submission.jobs.containsKey(id))
                            throw new IllegalArgumentException("unknown or canceled async call ID");
                    }
                    var listener = new Listener(++lastRegistration, frame, run, id);
                    listeners.add(listener);
                    if (id != null && block.submission.jobs.get(id) != null) {
                        deliverLate(listener, block.submission.jobs.get(id), boundary);
                        return;
                    }
                } else if (run.clearListeners) listeners.clear();
                else if (run.capture != null) capture(frame, run, boundary);
                else if (run.pause) {
                    boundary.pause(block);
                    if (frame.head() == null && block.frames.size() == 1 && !block.asyncRoot()) expireListeners(frame);
                    return;
                } else if (run.clear) {
                    clearBefore(block, boundary);
                    clearMoves.run();
                    boundary.revisit = true;
                }
            } catch (IllegalArgumentException error) {
                throw fail(frame, run, error);
            }
        }
    }

    private void capture(Frame frame, Run run, Boundary boundary) {
        var capture = run.capture;
        var submission = frame.block.submission;
        switch (capture.kind) {
            case SHOT -> {
                Path path = capture.literal != null ? capture.literal : capture.operands.path(frame.scope);
                captureActions.add(new CaptureAction(CaptureKind.SHOT, path, 0));
            }
            case BEGIN -> {
                if (recordingActive) throw new IllegalArgumentException("a recording is already active");
                var path = capture.operands.path(frame.scope);
                long interval = capture.operands.interval(frame.scope);
                recordingActive = true;
                if (interval == 0) {
                    videoStart = new VideoStart(frame, run);
                    boundary.work.addFirst(frame.block);
                    boundary.capture = true;
                }
                submission.recordingEndedAtStop = false;
                captureActions.add(new CaptureAction(CaptureKind.BEGIN, path, interval));
            }
            case END -> {
                if (!recordingActive || submission.recordingEndedAtStop) return;
                recordingActive = false;
                captureActions.add(new CaptureAction(CaptureKind.END, null, 0));
                boundary.work.addFirst(frame.block);
                boundary.capture = true;
            }
        }
    }

    private void choose(Frame frame, Run run, Choice choice) {
        for (var branch : choice.branches) {
            frame.lastLine = branch.line;
            try {
                if (branch.expr != null && !ScriptValues.bool(ScriptValues.evaluate(branch.expr, frame.scope))) continue;
            } catch (IllegalArgumentException error) {
                throw fail(frame, run.file, branch.line, error);
            }
            var block = frame.block;
            block.frames.push(new Frame(block, frame, FrameKind.BRANCH, frame.stack, branch.body,
                frame.scope.child(), null));
            return;
        }
    }

    private void iterate(Frame frame, Run run, Loop loop) {
        boolean forEach = loop.binding != null;
        boolean hasIteration;
        if (forEach) {
            if (frame.items == null)
                frame.items = ScriptValues.iteration(ScriptValues.evaluate(loop.expr, frame.scope)).iterator();
            hasIteration = frame.items.hasNext();
        } else {
            hasIteration = ScriptValues.bool(ScriptValues.evaluate(loop.expr, frame.scope));
        }
        if (!hasIteration) {
            frame.next();
            return;
        }
        var block = frame.block;
        if (!block.submission.chargeEntry(tick)) {
            abort(block.submission);
            throw new ValueFailure(block.submission.id, run.file, run.line, frame.stack,
                "zero-tick entry limit " + MAX_ENTRIES_PER_TICK + " entering " + (forEach ? "FOR" : "WHILE") + " iteration");
        }
        frame.lastLine = run.line;
        var scope = frame.scope.child();
        if (forEach) scope.declare(loop.binding, frame.items.next(), false);
        block.frames.push(new Frame(block, frame, FrameKind.ITERATION, frame.stack, loop.body, scope, null));
    }

    private static ReturnAssignment assignment(Frame frame, Run run) {
        if (run.values.op().equals("let")) {
            String name = run.values.declarationName();
            return new ReturnAssignment(frame, run, value -> frame.scope.declare(name, value, false));
        }
        var target = ScriptValues.target(run.values.target(), frame.scope);
        return new ReturnAssignment(frame, run, target::write);
    }

    private void clearBefore(Block block, Boundary boundary) {
        boolean removedDetached = false, removedEntry = false, removedCompletion = false;
        for (var older : List.copyOf(blocks)) {
            if (older == block) break;
            if (older == completingForeground) removedCompletion = true;
            if (older.submission == foreground) {
                if (older.detached) removedDetached = true;
                if (older.entry()) removedEntry = true;
            }
            boundary.paused.remove(older);
            removeBlock(older);
        }
        if (removedCompletion || removedEntry ||
                (removedDetached && completingForeground == null && !hasDetachedForeground())) {
            completingForeground = block;
        }
    }

    private Block enter(Block block, Frame parent, Run run) {
        var stack = parent.stack == null ? new ArrayList<Call>() : new ArrayList<>(parent.stack);
        var call = new Call(++lastCall, run.call, run.line, run.file);
        stack.add(call);
        String limit = null;
        if (stack.size() > 32) limit = "function depth limit 32";
        else if (!block.submission.chargeEntry(tick)) limit = "zero-tick entry limit " + MAX_ENTRIES_PER_TICK;
        if (limit != null) {
            abort(block.submission);
            throw new FunctionLimit(block.submission.id, run, List.copyOf(stack), limit);
        }
        var destination = run.values.assignment() ? assignment(parent, run) : null;
        var scope = new ScriptValues.Scope();
        var arguments = run.values.evaluateArgs(parent.scope);
        var params = block.submission.params.get(run.call);
        for (int i = 0; i < arguments.size(); ++i) scope.declare(params.get(i), arguments.get(i), false);
        var body = block.submission.functions.get(run.call);
        if (run.async()) {
            var id = asyncIdPrefix + call.id;
            if (destination != null) destination.write.accept(new JsonPrimitive(id));
            var child = new Block(block.submission, null, null, body, scope, id, List.copyOf(stack));
            child.id = ++lastId;
            child.group = ++lastGroup;
            block.submission.jobs.put(id, null);
            blocks.add(child);
            return child;
        }
        block.frames.push(new Frame(block, parent, FrameKind.FUNCTION, List.copyOf(stack), body, scope, destination));
        return null;
    }

    /** RETURN in a handler targets its registration, even when the owner is currently in a child call. */
    private void returnFromHandler(Block block, JsonElement value, Boundary boundary) {
        Frame owner = block.listener.owner.activation();
        if (block.detached || !blocks.contains(owner.block)) {
            if (!block.detached && owner.parent == null) cancelChildren(owner);
            removeBlock(block);
            boolean returnsFromEntry = owner.block.asyncId == null;
            if (block.submission == foreground && completingForeground == null &&
                    (returnsFromEntry || (block.detached && !hasDetachedForeground()))) {
                if (returnsFromEntry && owner.parent == null) returnValue = value;
                forgetForeground();
                boundary.end = true;
            }
            return;
        }
        unwindTo(owner.block, owner);
        leave(owner.block, owner, true, value, boundary);
        boundary.revisit = true;
    }

    /** True when this branch continues in its caller at the same boundary. */
    private boolean leave(Block block, Frame frame, boolean explicit, JsonElement value, Boundary boundary) {
        if (frame.kind != FrameKind.ROOT) {
            popFrame(block);
            if (frame.destination != null) {
                var destination = frame.destination;
                try {
                    destination.write.accept(value == null ? JsonNull.INSTANCE : value);
                } catch (IllegalArgumentException error) {
                    throw fail(destination.caller, destination.run, error);
                }
            }
            return true;
        }
        if ((explicit || block.asyncRoot()) && frame.registeredListener) cancelChildren(frame);
        expireListeners(frame);
        if (block.asyncRoot()) {
            var result = value == null ? JsonNull.INSTANCE : value.deepCopy();
            block.submission.jobs.put(block.asyncId, result);
            observe("Resolved", block.asyncId, resultFields(block.asyncId, result), boundary.journal);
            removeBlock(block);
            return false;
        }
        removeBlock(block);
        if (block.legacyFinal != null) {
            persistent.clear();
            persistent.addAll(block.legacyFinal);
        }
        if (block.submission != foreground) return false;
        if (block.listener != null) {
            if (!block.detached || completingForeground != null) return false;
            // Respawn removed the entry. Finish the request when its remaining death handlers finish.
            if (hasDetachedForeground()) return false;
        }
        returnValue = value;
        forgetForeground();
        boundary.end = true;
        return false;
    }

    private void unwindTo(Block block, Frame target) {
        while (block.current() != target) popFrame(block);
    }

    private void popFrame(Block block) {
        var frame = block.frames.pop();
        if (frame.registeredListener) cancelChildren(frame);
        expireListeners(frame);
        if (frame.local() && frame.lastLine != null) frame.parent.lastLine = frame.lastLine;
    }

    private void cancelChildren(Frame owner) {
        for (var other : List.copyOf(blocks))
            if (other.listener != null && other.listener.owner.descendsFrom(owner)) removeBlock(other);
        pending.removeIf(other -> other.listener.owner.descendsFrom(owner));
    }

    private void expireListeners(Frame frame) {
        if (frame.registeredListener) listeners.removeIf(l -> l.owner == frame);
    }

    private void removeBlock(Block block) {
        blocks.remove(block);
        listeners.removeIf(l -> l.owner.block == block);
        if (block.asyncRoot() && block.submission.jobs.get(block.asyncId) == null) {
            block.submission.jobs.remove(block.asyncId);
            listeners.removeIf(l -> block.asyncId.equals(l.origin.resolved_id));
        }
        if (block.listener != null) {
            if (block.listener.origin.resolved_id != null) listeners.remove(block.listener);
            else block.listener.handling = false;
        }
    }

    private ValueFailure fail(Frame frame, Run run, RuntimeException error) {
        return fail(frame, run.file, run.line, error);
    }

    private ValueFailure fail(Frame frame, String file, int line, RuntimeException error) {
        abort(frame.block.submission);
        var failure = new ValueFailure(frame.block.submission.id, file, line, frame.stack, error.getMessage());
        failure.initCause(error);
        return failure;
    }

    private void abort(Submission submission) {
        for (var other : List.copyOf(blocks))
            if (other.submission == submission) removeBlock(other);
        pending.removeIf(b -> b.submission == submission);
        listeners.removeIf(l -> l.owner.block.submission == submission);
        if (foreground == submission ||
                completingForeground != null && completingForeground.submission == submission) forgetForeground();
    }

    Tick input() {
        return input(KeyDispatch::resolve, rows -> null);
    }

    Tick input(ToIntFunction<String> resolveKey, Function<List<MouseDispatch.Row>,MouseDispatch.Prepared> prepareMouse) {
        var keys = new TreeMap<String,String>();
        var buttons = new TreeMap<Integer,String>();
        var moves = new ArrayList<MouseDispatch.Input>();
        var mouseRows = new ArrayList<MouseDispatch.Row>();
        var mouseSources = new ArrayList<Frame>();
        var durations = new HashMap<Frame,Long>();
        Set<String> legacyHeld = null;
        int line = 0;
        for (var block : blocks) {
            var frame = block.current();
            var run = frame.head();
            if (run == null) continue;
            try {
                if (run.values.delay() && !frame.waitStarted) {
                    long delay = ScriptValues.waitTicks(ScriptValues.evaluate(run.values.expr(), frame.scope));
                    durations.put(frame, delay);
                }
                List<MouseDispatch.Input> rowMoves;
                Map<Integer,String> rowButtons;
                boolean dynamic = run.values.input();
                if (dynamic) {
                    var resolved = run.values.evaluateInput(frame.scope, resolveKey);
                    keys.putAll(resolved.keys);
                    rowButtons = resolved.buttons;
                    rowMoves = resolved.moves;
                } else {
                    keys.putAll(run.keys);
                    rowButtons = run.mouse.buttons();
                    rowMoves = run.mouse.moves();
                }
                buttons.putAll(rowButtons);
                moves.addAll(rowMoves);
                if (dynamic || !rowMoves.isEmpty() || !rowButtons.isEmpty()) {
                    mouseRows.add(new MouseDispatch.Row(rowMoves, !rowButtons.isEmpty(), dynamic));
                    mouseSources.add(frame);
                }
            } catch (IllegalArgumentException error) {
                throw fail(frame, run, error);
            }
            if (run.legacyHeld != null) legacyHeld = run.legacyHeld;
            line = run.line;
        }
        MouseDispatch.Prepared prepared;
        try {
            prepared = prepareMouse.apply(mouseRows);
        } catch (MouseDispatch.PreflightFailure error) {
            var frame = mouseSources.get(error.row);
            throw fail(frame, frame.head(), error);
        }
        // A sibling's failure leaves the candidate tick unconsumed, including first-time waits.
        durations.forEach((frame, duration) -> {
            frame.remaining = duration;
            frame.waitStarted = true;
        });
        if (legacyHeld != null) {
            // Before legacy END we only know which previously persistent keys were definitely released.
            persistent.retainAll(legacyHeld);
            return new Tick(legacyHeld, new MouseDispatch.Actions(moves, buttons), line, prepared);
        }
        var wanted = new TreeSet<>(persistent);
        keys.forEach((key, action) -> {
            if (action.equals("release")) {
                persistent.remove(key);
                wanted.remove(key);
            } else {
                if (action.equals("press")) persistent.add(key);
                wanted.add(key);
            }
        });
        return new Tick(wanted, new MouseDispatch.Actions(moves, buttons), line, prepared);
    }

    void advance() {
        tick++;
        for (var block : blocks) {
            var frame = block.current();
            if (frame.remaining != 0) {
                frame.lastLine = frame.head().line;
                if (--frame.remaining == 0) frame.next();
            }
        }
    }

    List<ActiveCall> activeCalls() {
        var calls = new ArrayList<ActiveCall>();
        for (var block : blocks) inspectCall(block, calls);
        pending.stream().sorted(Comparator.comparingLong(b -> b.listener.order))
            .forEach(block -> inspectCall(block, calls));
        return calls.isEmpty() ? null : calls;
    }

    private static void inspectCall(Block block, List<ActiveCall> calls) {
        var frame = block.current();
        if (frame.stack == null) return;
        Integer lastLine = frame.lastLine;
        for (Frame scope = frame; lastLine == null && scope.local(); scope = scope.parent)
            lastLine = scope.parent.lastLine;
        Run next = null;
        for (Frame scope = frame; ; scope = scope.parent) {
            int start = scope.previewStart();
            if (start < scope.code.size()) {
                next = scope.code.get(start);
                break;
            }
            if (!scope.local()) break;
        }
        calls.add(new ActiveCall(block.id, frame.stack, lastLine, next == null ? "END" : next.source,
            next == null ? null : next.line, block.asyncId));
    }

    List<Entry> inspect() {
        var rows = new ArrayList<Entry>();
        for (var block : blocks) inspectBlock(block, rows);
        pending.stream().sorted(Comparator.comparingLong(b -> b.listener.order))
            .forEach(block -> inspectBlock(block, rows));
        return rows;
    }

    private static void inspectBlock(Block block, List<Entry> rows) {
        for (var frame : block.frames) {
            for (int i = frame.previewStart(); i < frame.code.size(); i++) {
                var run = frame.code.get(i);
                String remaining = run.ticks == 0 || (run.values.delay() && (i != frame.pc || !frame.waitStarted))
                    ? null : Long.toUnsignedString(i == frame.pc ? frame.remaining : run.ticks);
                rows.add(new Entry(block.id, run.line, run.file, run.source, remaining,
                    block.listener == null ? null : block.listener.origin, frame.stack, block.asyncId));
            }
        }
    }
}
