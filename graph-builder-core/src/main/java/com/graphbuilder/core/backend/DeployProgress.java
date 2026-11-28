package com.graphbuilder.core.backend;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * 部署进度回调，对应 Node 侧 {@code opts.onProgress(step, payload)}。
 *
 * <p>第一个参数是<b>步骤名</b>（{@code connecting} / {@code schema} / {@code cleaning} /
 * {@code vertices} / {@code edges} / {@code vectors} / {@code prune} / {@code closure} / {@code done}），
 * 第二个是该步骤的载荷对象（可能为空对象，但<b>不是</b> null——Node 侧每个调用点都写了 {@code {}}）。
 *
 * <p>{@code server} 侧的 {@code DeployProgressRegistry} 把它转成前端轮询的事件流；
 * 步骤名与 {@code routes/org-graph.js} 的 {@code DEPLOY_STEP_PLAN} 一一对应，改名会让进度条错乱。
 */
@FunctionalInterface
public interface DeployProgress {

    void onProgress(String step, JsonNode payload);

    /** 不发任何事件的实现，对应 Node 的 {@code typeof opts.onProgress === 'function' ? ... : () => {}}。 */
    DeployProgress NOOP = (step, payload) -> {
    };

    static DeployProgress orNoop(DeployProgress progress) {
        return progress == null ? NOOP : progress;
    }
}
