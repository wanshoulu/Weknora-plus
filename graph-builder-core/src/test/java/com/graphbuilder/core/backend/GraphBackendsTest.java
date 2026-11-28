package com.graphbuilder.core.backend;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.graphbuilder.core.json.Json;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static com.graphbuilder.core.backend.GraphBackendGolden.arr;
import static com.graphbuilder.core.backend.GraphBackendGolden.assertCase;
import static com.graphbuilder.core.backend.GraphBackendGolden.assertSectionCovered;
import static com.graphbuilder.core.backend.GraphBackendGolden.assertSectionSize;
import static com.graphbuilder.core.backend.GraphBackendGolden.obj;
import static com.graphbuilder.core.backend.GraphBackendGolden.shapeError;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * G 段对拍（{@code backendContract} 5 例）：图后端注册表与两个内建后端的形状。
 *
 * <p>对齐 Node 的 {@code graph-backend-contract.test.js}。这一段的价值在于把
 * <b>注册表的顺序敏感语义</b>钉住：自定义后端可以遮蔽内建 id、{@code listBackends} 去重后
 * 内建仍在前、{@code unregisterBackend} 会 trim 入参、resolve 内建时每次都新建实例。
 * 因此 {@code registryLifecycle} 是<b>一整条</b>用例（19 步顺序执行），拆开跑就失去了意义。
 *
 * <p>{@code validateBackend} 的形参是 {@code Object}：Node 的两级校验（「非空对象」与
 * 「有契约方法」）在 Java 里只能靠放宽形参类型复刻——{@code instanceof GraphBackend}
 * 之前的分支对应 {@code typeof impl !== 'object'}，之后对应 {@code typeof impl[method] !== 'function'}。
 * JS 的数组也是 object，所以 {@code arrayBackend} 报的是「缺少契约方法」而不是「必须是非空对象」。
 *
 * <p>golden 重算方式见 docs/03-parity-testing.md §3.12。
 */
@DisplayName("图后端契约：backendIdOf / validateBackend / 注册表生命周期 / 内建形状")
class GraphBackendsTest {

    private static final String SECTION = "backendContract";

    // ══════════════ backendIdOf ══════════════

    @Test
    @DisplayName("backendIdOf：缺省与空白一律回落 neo4j，数字走 JS 的 String() 口径")
    void backendIdOf() {
        ObjectNode result = Json.obj();
        result.put("undefined", GraphBackends.backendIdOf(null));
        result.put("null", GraphBackends.backendIdOf(NullNode.getInstance()));
        result.put("emptyObject", GraphBackends.backendIdOf(Json.obj()));
        result.put("neo4j", GraphBackends.backendIdOf(target("neo4j")));
        result.put("hugegraph", GraphBackends.backendIdOf(target("hugegraph")));
        result.put("padded", GraphBackends.backendIdOf(target("  hugegraph  ")));
        result.put("emptyString", GraphBackends.backendIdOf(target("")));
        result.put("blankString", GraphBackends.backendIdOf(target("   ")));
        ObjectNode numeric = Json.obj();
        Json.putNumber(numeric, "backend", 123d);
        result.put("number", GraphBackends.backendIdOf(numeric));
        ObjectNode nullBackend = Json.obj();
        nullBackend.putNull("backend");
        result.put("nullBackend", GraphBackends.backendIdOf(nullBackend));

        ObjectNode payload = Json.obj();
        payload.set("result", result);
        assertCase(SECTION, "backendIdOf", payload);
    }

    // ══════════════ validateBackend ══════════════

    @Test
    @DisplayName("validateBackend：两级校验的错误文案与「原样返回同一实例」")
    void validateBackend() {
        ObjectNode outcomes = Json.obj();
        FakeBackend ok = new FakeBackend("ok", false);
        outcomes.set("ok", validateOutcome("ok", ok, ok));
        outcomes.set("null", validateOutcome("null", null, null));
        // Java 没有 undefined：Node 的 undefined 与 null 走同一条 !impl 分支，文案只差 id
        outcomes.set("undefined", validateOutcome("undefined", null, null));
        outcomes.set("string", validateOutcome("string", null, "neo4j"));
        outcomes.set("number", validateOutcome("number", null, 42));
        outcomes.set("emptyObject", validateOutcome("emptyObject", null, Json.obj()));
        outcomes.set("wrongType", validateOutcome("wrongType", null, obj("deployDocument", "nope")));
        outcomes.set("arrayBackend", validateOutcome("arrayBackend", null, arr(Json.obj())));

        ObjectNode payload = Json.obj();
        payload.set("result", outcomes);
        assertCase(SECTION, "validateBackend", payload);
    }

    // ══════════════ 注册表生命周期 ══════════════

    @Test
    @DisplayName("registryLifecycle：19 步顺序语义（遮蔽内建 id / 去重 / trim / 四条错误出口）")
    void registryLifecycle() {
        GraphBackends registry = new GraphBackends(null, Map.of());
        ArrayNode steps = Json.arr();

        steps.add(snapshot(registry, "initial"));
        steps.add(step("registerCustom", "ok",
                registry.registerBackend("custom-a", new FakeBackend("custom-a", false)) != null));
        steps.add(snapshot(registry, "afterRegisterCustom"));

        ObjectNode resolveCustom = Json.obj();
        resolveCustom.put("label", "resolveCustom");
        resolveCustom.put("id", registry.resolveBackend(target("custom-a")).id());
        steps.add(resolveCustom);

        ObjectNode resolveDefault = Json.obj();
        resolveDefault.put("label", "resolveDefault");
        resolveDefault.set("keys", contractKeys(registry.resolveBackend(Json.obj())));
        steps.add(resolveDefault);

        // 自定义后端可以**遮蔽**内建 id
        steps.add(step("registerShadow", "ok",
                registry.registerBackend("neo4j", new FakeBackend("neo4j", true)) != null));
        steps.add(shadowStep("resolveShadowed", registry, true));
        steps.add(snapshot(registry, "afterShadow"));
        steps.add(deletedStep("unregisterShadow", registry.unregisterBackend("neo4j")));
        steps.add(shadowStep("resolveAfterUnshadow", registry, false));
        steps.add(deletedStep("unregisterMissing", registry.unregisterBackend("nope")));
        steps.add(deletedStep("unregisterPadded", registry.unregisterBackend("  custom-a  ")));
        steps.add(snapshot(registry, "afterUnregister"));

        steps.add(errorStep("registerBlankId", () -> registry.registerBackend("   ", new FakeBackend("x", false))));
        steps.add(errorStep("registerNullId", () -> registry.registerBackend(null, new FakeBackend("x", false))));
        steps.add(errorStep("registerInvalidImpl", () -> registry.registerBackend("bad", obj("nope", true))));
        steps.add(errorStep("resolveUnknown", () -> registry.resolveBackend(target("unknown-x"))));
        steps.add(snapshot(registry, "final"));

        ObjectNode result = Json.obj();
        result.set("steps", steps);
        ObjectNode payload = Json.obj();
        payload.set("result", result);
        assertCase(SECTION, "registryLifecycle", payload);

        assertThat(registry.customCount()).as("四条错误出口都不该留下注册项").isZero();
    }

    // ══════════════ 内建后端形状 ══════════════

    @Test
    @DisplayName("builtinShapes：两个内建后端的契约面与 capabilities（不触发任何连接）")
    void builtinShapes() {
        GraphBackends registry = new GraphBackends(null, Map.of());
        ObjectNode shapes = Json.obj();
        for (String id : List.of("neo4j", "hugegraph")) {
            GraphBackend impl = registry.resolveBackend(target(id));
            ObjectNode shape = Json.obj();
            shape.set("keys", contractKeys(impl));
            shape.put("hasDeployDocument", hasContractMethod(impl, "deployDocument"));
            shape.set("capabilities", impl.capabilities().deepCopy());
            shape.put("id", impl.id());
            shapes.set(id, shape);
        }
        ObjectNode payload = Json.obj();
        payload.set("result", shapes);
        assertCase(SECTION, "builtinShapes", payload);

        // resolve 内建每次新建实例：后端对象带传输与时钟依赖，跨部署复用会串进度回调
        assertThat(registry.resolveBackend(target("hugegraph")))
                .isNotSameAs(registry.resolveBackend(target("hugegraph")));
        assertThat(registry.listBackends()).containsExactly("neo4j", "hugegraph");
    }

    @Test
    @DisplayName("REQUIRED_METHODS：契约只强制 deployDocument 一个方法")
    void requiredMethods() {
        ObjectNode payload = Json.obj();
        payload.set("result", arr(GraphBackends.REQUIRED_METHODS));
        assertCase(SECTION, "requiredMethods", payload);

        assertThat(GraphBackends.BUILTIN_BACKENDS).containsExactly("neo4j", "hugegraph");
    }

    // ── 载荷构造助手（键序即契约，逐条对齐 dump 脚本的 sectionContract）──

    private static ObjectNode target(String backend) {
        return obj("backend", backend);
    }

    private static ObjectNode snapshot(GraphBackends registry, String label) {
        ObjectNode step = Json.obj();
        step.put("label", label);
        ArrayNode list = Json.arr();
        registry.listBackends().forEach(list::add);
        step.set("list", list);
        return step;
    }

    private static ObjectNode step(String label, String key, boolean value) {
        ObjectNode step = Json.obj();
        step.put("label", label);
        step.put(key, value);
        return step;
    }

    private static ObjectNode deletedStep(String label, boolean deleted) {
        return step(label, "deleted", deleted);
    }

    /** {@code resolveBackend(...).shadow === true}：Java 侧读 FakeBackend 的遮蔽标记。 */
    private static ObjectNode shadowStep(String label, GraphBackends registry, boolean expected) {
        GraphBackend resolved = registry.resolveBackend(target("neo4j"));
        boolean shadow = resolved instanceof FakeBackend fake && fake.shadow();
        ObjectNode step = Json.obj();
        step.put("label", label);
        step.put("shadow", shadow);
        assertThat(shadow).as("%s 的遮蔽状态", label).isEqualTo(expected);
        return step;
    }

    private static ObjectNode errorStep(String label, Supplier<Object> action) {
        ObjectNode step = Json.obj();
        step.put("label", label);
        try {
            action.get();
            step.put("threw", false);
        } catch (RuntimeException error) {
            step.set("error", shapeError(error));
        }
        return step;
    }

    private static JsonNode validateOutcome(String id, GraphBackend expected, Object impl) {
        ObjectNode outcome = Json.obj();
        try {
            GraphBackend returned = GraphBackends.validateBackend(id, impl);
            outcome.put("ok", true);
            outcome.put("same", returned == expected);
        } catch (RuntimeException error) {
            outcome.set("error", shapeError(error));
        }
        return outcome;
    }

    /** {@code Object.keys(impl).sort()} 的 Java 对应物：契约接口的方法名排序。 */
    private static ArrayNode contractKeys(GraphBackend impl) {
        List<String> names = new ArrayList<>();
        for (Method method : GraphBackend.class.getDeclaredMethods()) {
            if (!method.isSynthetic()) {
                names.add(method.getName());
            }
        }
        Collections.sort(names);
        ArrayNode array = Json.arr();
        names.forEach(array::add);
        return array;
    }

    private static boolean hasContractMethod(GraphBackend impl, String name) {
        try {
            GraphBackend.class.getDeclaredMethod(name, DeployRequest.class);
            return true;
        } catch (NoSuchMethodException missing) {
            return false;
        }
    }

    @AfterAll
    static void goldenGuards() {
        assertSectionSize(SECTION);
        assertSectionCovered(SECTION);
    }

    /** 宿主注册的自定义后端：{@code deployDocument} 存在即满足契约，其余键只影响断言。 */
    private static final class FakeBackend implements GraphBackend {

        private final String id;
        private final boolean shadow;

        private FakeBackend(String id, boolean shadow) {
            this.id = id;
            this.shadow = shadow;
        }

        private boolean shadow() {
            return shadow;
        }

        @Override
        public String id() {
            return id;
        }

        @Override
        public ObjectNode capabilities() {
            return obj("nativeVector", false, "multiLabel", false, "externalVector", true);
        }

        @Override
        public ObjectNode deployDocument(DeployRequest request) {
            return obj("ok", true);
        }
    }
}
