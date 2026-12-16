package com.graphbuilder.server.config;

import com.graphbuilder.server.adapter.MinaSshTunnelTransport;
import com.graphbuilder.server.spi.SshTunnelTransport;
import org.apache.sshd.client.SshClient;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Apache MINA SSHD 在类路径上时，为三条部署隧道装上默认的 SSH 传输实现。
 *
 * <p>与 {@link PoiDocumentExtractorConfiguration} 同款退避写法：{@code sshd-core} 在本模块是
 * {@code <optional>true</optional>} 的编译依赖，打 fat jar 时自带，但宿主以 starter 方式引入时
 * <b>不会</b>被传递过去。宿主没引 SSHD 时本配置整体跳过，服务照常启动，
 * {@link com.graphbuilder.server.service.SshTunnels} 拿到 null 传输层——此时只有配了直连
 * URL（{@code NEO4J_DEPLOY_URL} / {@code HUGEGRAPH_DEPLOY_URL} / {@code MILVUS_URL}）的目标可用，
 * 只配 {@code *_SSH_HOST} 的目标会在部署时报 502 {@code ORG_GRAPH_DEPLOY_*_TUNNEL_FAILED}。
 * 条件判断走 ASM 元数据，类不存在时本类根本不会被加载，不会因为 {@code import} 而炸。
 *
 * <p>Bean 名 {@code sshTunnelTransport} 是宿主的<b>覆盖点</b>：平台若已有统一的堡垒机 /
 * 跳板机接入方案（或干脆用 K8s port-forward 替代进程内隧道），注册同名 Bean 即可顶掉默认实现，
 * 无需引入 SSHD 依赖。
 *
 * @see SshTunnelTransport
 * @see MinaSshTunnelTransport
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnClass(SshClient.class)
public class SshTunnelConfiguration {

    @Bean(name = "sshTunnelTransport")
    @ConditionalOnMissingBean(name = "sshTunnelTransport")
    public SshTunnelTransport sshTunnelTransport() {
        return new MinaSshTunnelTransport();
    }
}
