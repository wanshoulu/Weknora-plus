package com.graphbuilder.server.config;

import com.graphbuilder.server.store.AssetRegistryStore;
import com.graphbuilder.server.store.AssetStore;
import com.graphbuilder.server.adapter.BuiltinTemplateLibrary;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.stereotype.Component;

/**
 * 启动自检：与 Node 侧 {@code server.js} 启动时的幂等迁移同性质 ——
 * 播种内置模板、迁移资产私有模板、校准 manifest 版本链，并打印可用资产数，
 * 避免「起得来但数据不对」。
 *
 * <p>三步的<b>顺序是有意义的</b>：播种必须在迁移之前。{@code migrateAssetTemplates} 干的是
 * 「把模板库里的历史私有副本搬进资产目录」，库还没铺好就迁移等于迁了个空；
 * 而 manifest 校准要读各资产的版本文件，与模板无关，放最后。
 */
@Component
public class StartupReconciler implements SmartInitializingSingleton {

    private static final Logger LOG = LoggerFactory.getLogger(StartupReconciler.class);

    private final AssetRegistryStore registryStore;
    private final AssetStore assetStore;
    private final BuiltinTemplateLibrary builtinTemplates;
    private final GraphBuilderProperties properties;

    public StartupReconciler(AssetRegistryStore registryStore, AssetStore assetStore,
                             BuiltinTemplateLibrary builtinTemplates, GraphBuilderProperties properties) {
        this.registryStore = registryStore;
        this.assetStore = assetStore;
        this.builtinTemplates = builtinTemplates;
        this.properties = properties;
    }

    @Override
    public void afterSingletonsInstantiated() {
        BuiltinTemplateLibrary.Result seeded = builtinTemplates.seed(
                registryStore.paths().templateLibraryDir(),
                properties.getTemplate().getBuiltinDir());
        registryStore.migrateAssetTemplates();
        registryStore.reconcileManifests(assetStore);
        LOG.info("[graph-builder] 数据目录 {}，已注册资产 {} 个，模板库 补 {} 个 / 已有 {} 个{}{}",
                registryStore.paths().dataDir(), registryStore.records().size(),
                seeded.copied().size(), seeded.skipped().size(),
                seeded.copied().isEmpty() ? "" : "：" + seeded.copied(),
                seeded.failed().isEmpty() ? "" : "，失败 " + seeded.failed().size() + " 个：" + seeded.failed());
    }
}
