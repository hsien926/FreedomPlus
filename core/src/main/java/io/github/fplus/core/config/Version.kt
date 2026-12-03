package io.github.fplus.core.config

import android.content.Context
import com.freegang.extension.child
import io.github.fplus.ProjectInfo
import java.io.File

/**
 * 版本信息。
 *
 * 说明：内置的远程版本检查（OTA）已整体下线。
 * 本对象不再持有任何 GitHub API 地址，也不再发起任何网络请求，
 * 只负责维护一份随包分发的本地版本适配列表。
 *
 * 版本适配列表的取用顺序：
 * 1. 配置目录下的缓存副本（首次由 assets 释放）
 * 2. 直接读 assets 内的原始副本
 */
object Version {

    private fun configFile(context: Context): File {
        return context.filesDir
            .child("fplus")
            .child(ProjectInfo.VERSIONS_ASSET)
    }

    /**
     * 从包内释放/刷新版本适配列表到配置目录。
     *
     * 旧实现只在缓存不存在时写入，模块升级后新增的适配版本（如 41.4.0）
     * 会被旧缓存挡住，导致首页一直显示旧列表。这里改为内容不一致即刷新。
     */
    fun ensureLocalVersions(context: Context) {
        runCatching {
            val text = readAssetVersions(context) ?: return
            writeCacheIfChanged(context, text)
        }
    }

    /**
     * 读取版本适配列表。仅读本地，不联网。
     *
     * 以包内 assets 为准，保证模块升级后立即生效；assets 读取失败时才回退到缓存。
     */
    fun getVersions(context: Context): String? {
        val text = readAssetVersions(context)
        if (text != null) {
            writeCacheIfChanged(context, text)
            return text
        }
        return runCatching {
            configFile(context)
                .takeIf { it.exists() && it.length() > 0L }
                ?.readText()
        }.getOrNull()
    }

    /** 读取包内版本列表；内容为空时返回 null。 */
    private fun readAssetVersions(context: Context): String? {
        return runCatching {
            context.assets.open(ProjectInfo.VERSIONS_ASSET).use {
                it.readBytes().decodeToString()
            }.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    /** 包内列表与缓存不一致时同步缓存，避免升级后继续使用旧版本列表。 */
    private fun writeCacheIfChanged(context: Context, text: String) {
        runCatching {
            val cache = configFile(context)
            if (cache.exists() && cache.readText() == text) return

            cache.parentFile?.mkdirs()
            cache.writeText(text)
        }
    }
}
