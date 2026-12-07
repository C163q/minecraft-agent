package mcagent;

import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import java.util.List;

public final class ScriptValuesTest {
    private static JsonElement json(String source) { return JsonParser.parseString(source); }

    private static void check(boolean condition) {
        if (!condition) throw new AssertionError();
    }

    private static void fails(Runnable action, String message) {
        try {
            action.run();
            throw new AssertionError("Expected error: " + message);
        } catch (ScriptValues.Failure error) {
            if (!error.getMessage().contains(message)) throw error;
        }
    }

    private static void numbers() {
        var scope = new ScriptValues.Scope();
        var maxWait = ScriptValues.evaluate(json("""
            ["/",["+",["num","36893488147419103228"],["num","2"]],["num","2"]]
            """), scope);
        check(maxWait.toString().equals("18446744073709551615"));
        check(ScriptValues.waitTicks(maxWait) == -1L);
        var fraction = ScriptValues.evaluate(json("[\"/\",[\"num\",\"5\"],[\"num\",\"2\"]]"), scope);
        check(fraction.toString().equals("2.5"));
        fails(() -> ScriptValues.waitTicks(fraction), "positive integer");
        var floor = ScriptValues.evaluate(json("[\"Floor\",[\"neg\",[\"num\",\".8\"]]]"), scope);
        check(floor.toString().equals("-1"));
        var nearInteger = ScriptValues.evaluate(json("""
            ["/",["+",["num","2e40"],["num","1"]],["-",["num","2e40"],["num","1"]]]
            """), scope);
        fails(() -> ScriptValues.waitTicks(nearInteger), "positive integer");
        check(ScriptValues.evaluate(json("[\"num\",\"1.5e200\"]"), scope).getAsBigDecimal().precision() >= 2);
        fails(() -> ScriptValues.evaluate(json("[\"num\",\"1e2147483647\"]"), scope), "limit");
        fails(() -> ScriptValues.constant(json("[\"+\",[\"var\",\"a\"],[\"/\",[\"num\",\"1\"],[\"num\",\"0\"]]]")), "division by zero");
        fails(() -> ScriptValues.constant(json("[\"+\",[\"lit\",true],[\"num\",\"0\"]]")), "number");
        fails(() -> ScriptValues.constant(json("[\"/\",[\"var\",\"a\"],[\"num\",\"0\"]]")), "division by zero");
        fails(() -> ScriptValues.constant(json("[\"+\",[\"var\",\"a\"],[\"lit\",true]]")), "number");
        fails(() -> ScriptValues.constant(json("[\"index\",[\"var\",\"a\"],[\"lit\",false]]")), "index");
    }

    private static void comparisons() {
        var scope = new ScriptValues.Scope();
        scope.declare("left", json("""
            {"nested":[null,9007199254740992.0,true,"a"],"zero":-0.0}
            """), false);
        scope.declare("equal", json("""
            {"zero":0,"nested":[null,9007199254740992,true,"a"]}
            """), false);
        scope.declare("different", json("""
            {"nested":[null,9007199254740993,true,"a"],"zero":0}
            """), false);
        check(ScriptValues.evaluate(json("""
            ["==",["var","left"],["var","equal"]]
            """), scope).getAsBoolean());
        check(ScriptValues.evaluate(json("""
            ["!=",["var","left"],["var","different"]]
            """), scope).getAsBoolean());
        check(!ScriptValues.constant(json("""
            ["==",["object",["a",["lit",null]]],["object",["b",["lit",null]]]]
            """)).orElseThrow().getAsBoolean());
        check(!ScriptValues.constant(json("""
            ["==",["array",["lit",false]],["array",["num","0"]]]
            """)).orElseThrow().getAsBoolean());
        check(!ScriptValues.constant(json("""
            ["==",["num","1"],["lit","1"]]
            """)).orElseThrow().getAsBoolean());
        check(!ScriptValues.constant(json("""
            ["==",["lit","a"],["lit","A"]]
            """)).orElseThrow().getAsBoolean());
        check(ScriptValues.constant(json("""
            ["<",["num","9007199254740992"],["num","9007199254740993"]]
            """)).orElseThrow().getAsBoolean());
        check(ScriptValues.constant(json("""
            [">=",["num","1"],["num","1.0"]]
            """)).orElseThrow().getAsBoolean());
        fails(() -> ScriptValues.constant(json("""
            ["<",["<",["num","1"],["num","2"]],["num","3"]]
            """)), "number");
        fails(() -> ScriptValues.constant(json("""
            [">",["var","x"],["lit","3"]]
            """)), "number");
    }

    private static void booleanNegationAndCollectionLength() {
        check(ScriptValues.constant(json("""
            ["!",["lit",false]]
            """)).orElseThrow().getAsBoolean());
        fails(() -> ScriptValues.constant(json("""
            ["Len",["array",["var","a"],["!",["num","0"]]]]
            """)), "boolean");
        var scope = new ScriptValues.Scope();
        scope.declare("a", json("\"false\""), false);
        var dynamicNot = json("""
            ["!",["var","a"]]
            """);
        check(ScriptValues.constant(dynamicNot).isEmpty());
        fails(() -> ScriptValues.evaluate(dynamicNot, scope), "boolean");
        check(ScriptValues.constant(json("""
            ["Len",["array"]]
            """)).orElseThrow().getAsInt() == 0);
        check(ScriptValues.constant(json("""
            ["Len",["object",["x",["lit",null]],["y",["lit",true]]]]
            """)).orElseThrow().getAsInt() == 2);
        fails(() -> ScriptValues.constant(json("""
            ["Len",["lit","abc"]]
            """)), "array or object");
    }

    private static void iterationUsesCollectionSnapshots() {
        var array = json("""
            [{"value":[1]}, null, 3]
            """).getAsJsonArray();
        var items = ScriptValues.iteration(array);
        array.get(0).getAsJsonObject().getAsJsonArray("value").set(0, json("2"));
        array.remove(1);
        check(items.get(0).toString().equals("{\"value\":[1]}"));
        check(items.get(1).isJsonNull());
        check(items.get(2).getAsInt() == 3);

        // UTF-16 ordering would put the surrogate pair before the BMP private-use key.
        String supplementary = new String(Character.toChars(0x10000));
        String privateUse = "\uE000";
        var object = json("{}").getAsJsonObject();
        object.addProperty(supplementary, 1);
        object.addProperty(privateUse, 2);
        object.addProperty("aa", 3);
        object.addProperty("a", 4);
        var fields = ScriptValues.iteration(object);
        object.remove("a");
        check(fields.stream().map(JsonElement::getAsString).toList().equals(
            List.of("a", "aa", privateUse, supplementary)));
        check(ScriptValues.iteration(json("[]")).isEmpty());
        fails(() -> ScriptValues.iteration(json("null")), "array or object");
    }

    private static void capturedScopesAndValueCopies() {
        var scope = new ScriptValues.Scope();
        scope.declare("original", json("{\"pos\":[1],\"block-id\":\"stone\"}"), false);
        var original = json("[\"var\",\"original\"]");
        scope.declare("copy", ScriptValues.evaluate(original, scope), false);
        var copy = json("[\"var\",\"copy\"]");
        var child = scope.child();
        scope.declare("later", json("1"), false);
        fails(() -> ScriptValues.evaluate(json("[\"var\",\"later\"]"), child), "undeclared");
        var path = json("[\"index\",[\"field\",[\"var\",\"copy\"],\"pos\"],[\"num\",\"0\"]]");
        ScriptValues.target(path, scope).write(json("2"));
        check(ScriptValues.evaluate(path, child).getAsInt() == 2);
        child.declare("copy", json("null"), true);
        check(ScriptValues.evaluate(copy, child).isJsonNull());
        fails(() -> ScriptValues.target(path, child), "read-only");
        check(ScriptValues.evaluate(original, scope).getAsJsonObject().getAsJsonArray("pos").get(0).getAsInt() == 1);
        check(ScriptValues.evaluate(json("[\"index\",[\"var\",\"original\"],[\"lit\",\"block-id\"]]"), scope).getAsString().equals("stone"));
        check(ScriptValues.evaluate(json("[\"field\",[\"field\",[\"var\",\"original\"],\"missing\"],\"next\"]"), scope).isJsonNull());
    }

    private static void frozenPathsAndAtomicWrites() {
        var scope = new ScriptValues.Scope();
        var items = json("[\"var\",\"items\"]");
        var i = json("[\"var\",\"i\"]");
        var indexed = json("[\"index\",[\"var\",\"items\"],[\"var\",\"i\"]]");
        scope.declare("items", json("[0,1]"), false);
        scope.declare("i", json("0"), false);
        var target = ScriptValues.target(indexed, scope);
        ScriptValues.target(i, scope).write(json("1"));
        ScriptValues.target(indexed, scope).write(json("20"));
        target.write(json("10"));
        check(ScriptValues.evaluate(items, scope).toString().equals("[10,20]"));
        ScriptValues.target(items, scope).write(json("[]"));
        fails(() -> target.write(json("30")), "out of bounds");
        check(ScriptValues.evaluate(items, scope).toString().equals("[]"));
        fails(() -> ScriptValues.evaluate(indexed, scope), "out of bounds");
    }

    private static void printing() {
        var text = ScriptValues.format("{{}} $v={} {}", List.of(json("\"a//b\""), json("{\"c\":true}")));
        check(text.equals("{} $v=a//b {\"c\":true}\n"));
        fails(() -> ScriptValues.validateFormat("oops {", 0), "brace");
        fails(() -> ScriptValues.validateFormat("{}", 0), "placeholder");
    }

    private static void stringExpressions() {
        var scope = new ScriptValues.Scope();
        check(ScriptValues.evaluate(json("""
            ["+",["+",["lit","run-"],["Str",["num","3"]]],["lit",".png"]]
            """), scope).getAsString().equals("run-3.png"));
        check(ScriptValues.evaluate(json("""
            ["Str",["object",["html",["lit","<x>"]],["empty",["lit",null]]]]
            """), scope).getAsString().equals("{\"html\":\"<x>\",\"empty\":null}"));
        for (String value : List.of("[\"lit\",null]", "[\"lit\",false]", "[\"num\",\"42\"]", "[\"lit\",\"a//b\"]",
                "[\"array\",[\"object\",[\"c\",[\"lit\",true]]]]")) {
            var operand = ScriptValues.evaluate(json(value), scope);
            String converted = ScriptValues.evaluate(json("[\"Str\"," + value + "]"), scope).getAsString();
            check((converted + "\n").equals(ScriptValues.format("{}", List.of(operand))));
        }
        scope.declare("n", json("1"), false);
        var mixed = json("[\"+\",[\"lit\",\"run-\"],[\"var\",\"n\"]]");
        check(ScriptValues.constant(mixed).isEmpty());
        fails(() -> ScriptValues.evaluate(mixed, scope), "two numbers or two strings");
        fails(() -> ScriptValues.constant(json("[\"+\",[\"lit\",\"run-\"],[\"num\",\"1\"]]")), "two numbers or two strings");
    }

    private static void stringResultsRespectSizeLimit() {
        var scope = new ScriptValues.Scope();
        scope.declare("text", new JsonPrimitive("a".repeat(1 << 20)), false);
        check(ScriptValues.evaluate(json("[\"Str\",[\"var\",\"text\"]]"), scope).getAsString().length() == 1 << 20);
        fails(() -> ScriptValues.evaluate(json("[\"+\",[\"var\",\"text\"],[\"lit\",\"b\"]]"), scope), "string exceeds");
        fails(() -> ScriptValues.evaluate(json("[\"Str\",[\"array\",[\"var\",\"text\"]]]"), scope), "string exceeds");
    }

    private static void resolvedListenerOperands() {
        var target = json("""
            {"expr":["index",["var","jobs"],["num","0"]],"bind":"hit"}
            """).getAsJsonObject();
        var values = InputValues.read(target, "Resolved", null, false);
        check(values.expr().equals(target.get("expr")) && values.binding().equals("hit"));
        for (String invalid : List.of("{}", "{\"expr\":[\"num\",\"1\"]}")) {
            try {
                InputValues.read(json(invalid).getAsJsonObject(), "Resolved", null, false);
                throw new AssertionError("accepted invalid completion ID expression: " + invalid);
            } catch (IllegalArgumentException expected) {
                check(expected.getMessage().contains("expression") || expected.getMessage().contains("string"));
            }
        }
    }

    public static void main(String[] args) {
        stringExpressions();
        stringResultsRespectSizeLimit();
        resolvedListenerOperands();
        numbers();
        comparisons();
        booleanNegationAndCollectionLength();
        iterationUsesCollectionSnapshots();
        capturedScopesAndValueCopies();
        frozenPathsAndAtomicWrites();
        printing();
    }
}
