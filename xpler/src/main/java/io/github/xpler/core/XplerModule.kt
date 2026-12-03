package io.github.xpler.core

import android.content.Context
import android.content.pm.PackageInfo
import android.os.Build
import io.github.xpler.utils.XplerUtils
import java.io.File

class XplerModule private constructor() {
    private lateinit var mModulePath: String
    private var mPackageInfo: PackageInfo? = null

    companion object {
        private val instance = XplerModule()

        /**
         * 初始化Xpler
         *
         * @param modulePath 模块路径
         */
        fun initModule(modulePath: String) {
            instance.mModulePath = modulePath
        }

        /**
         * 模块路径
         */
        val modulePath: String
            get() = instance.mModulePath

        // 旧 XModuleResources（模块资源替换）在现代 API 中已移除。
        // 本仓库的资源注入走 PluginResources 自己的 AssetManager.addAssetPath，
        // 不依赖框架资源钩子，因此这里只保留模块路径与包信息。

        /**
         * 模块PackageInfo
         *
         * @param context Context
         */
        fun modulePackageInfo(context: Context): PackageInfo? {
            return instance.mPackageInfo
                ?: XplerUtils.getApkPackageInfo(context, File(instance.mModulePath))
                    .also { instance.mPackageInfo = it }
        }

        /**
         * 模块版本名
         *
         * @param context Context
         */
        fun moduleVersionName(context: Context): String? {
            return modulePackageInfo(context)?.versionName
        }

        /**
         * 模块版本号
         *
         * @param context Context
         */
        fun moduleVersionCode(context: Context): Long? {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                modulePackageInfo(context)?.longVersionCode
            } else {
                modulePackageInfo(context)?.versionCode?.toLong()
            }
        }
    }
}