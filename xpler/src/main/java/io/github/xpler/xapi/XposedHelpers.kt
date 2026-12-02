// Kotlin · XposedHelpers.kt · libxposed API 102 兼容层
package io.github.xpler.xapi

import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

/**
 * 旧 `XposedHelpers` 的等价实现。
 *
 * libxposed 102 明确不再提供 `XposedHelpers`（只保留 `hook` / `getInvoker` 等框架能力），
 * 因此这里用纯 JDK 反射还原业务侧实际用到的查找、读写、调用语义：
 * - 类、字段、方法查找沿继承链向上；
 * - `callMethod` / `callStaticMethod` 先精确匹配，再按可赋值性选最贴近的重载；
 * - 被调方法抛出的异常包装成 `InvocationTargetError`，与旧 API 一致。
 */
object XposedHelpers {

    fun findClass(className: String, classLoader: ClassLoader?): Class<*> {
        val name = normalizeClassName(className)
        return try {
            Class.forName(name, false, classLoader)
        } catch (e: ClassNotFoundException) {
            // 部分宿主的类名以 Lxxx; 形式传入，这里再做一次兜底解析。
            throw ClassNotFoundException("找不到类：$className", e)
        }
    }

    fun findField(clazz: Class<*>, fieldName: String): Field {
        var current: Class<*>? = clazz
        while (current != null) {
            try {
                return current.getDeclaredField(fieldName).apply { isAccessible = true }
            } catch (_: NoSuchFieldException) {
                current = current.superclass
            }
        }
        throw NoSuchFieldError("$clazz#$fieldName")
    }

    fun findMethodExact(clazz: Class<*>, methodName: String, vararg parameterTypes: Any?): Method {
        val types = parameterTypes.map { toClass(it, clazz.classLoader) }.toTypedArray()
        var current: Class<*>? = clazz
        while (current != null) {
            try {
                return current.getDeclaredMethod(methodName, *types).apply { isAccessible = true }
            } catch (_: NoSuchMethodException) {
                current = current.superclass
            }
        }
        throw NoSuchMethodError("$clazz#$methodName(${types.joinToString(",")})")
    }

    fun findConstructorExact(clazz: Class<*>, vararg parameterTypes: Any?): Constructor<*> {
        val types = parameterTypes.map { toClass(it, clazz.classLoader) }.toTypedArray()
        return try {
            clazz.getDeclaredConstructor(*types).apply { isAccessible = true }
        } catch (e: NoSuchMethodException) {
            throw NoSuchMethodError("$clazz(${types.joinToString(",")})")
        }
    }

    fun getObjectField(obj: Any, fieldName: String): Any? {
        return findField(obj.javaClass, fieldName).get(obj)
    }

    fun setObjectField(obj: Any, fieldName: String, value: Any?) {
        findField(obj.javaClass, fieldName).set(obj, value)
    }

    fun getStaticObjectField(clazz: Class<*>, fieldName: String): Any? {
        return findField(clazz, fieldName).get(null)
    }

    fun setStaticObjectField(clazz: Class<*>, fieldName: String, value: Any?) {
        findField(clazz, fieldName).set(null, value)
    }

    fun callMethod(obj: Any, methodName: String, vararg args: Any?): Any? {
        return invoke(findMethodBestMatch(obj.javaClass, methodName, null, args), obj, args)
    }

    fun callMethod(
        obj: Any,
        methodName: String,
        parameterTypes: Array<Class<*>>,
        vararg args: Any?,
    ): Any? {
        return invoke(findMethodBestMatch(obj.javaClass, methodName, parameterTypes, args), obj, args)
    }

    fun callStaticMethod(clazz: Class<*>, methodName: String, vararg args: Any?): Any? {
        return invoke(findMethodBestMatch(clazz, methodName, null, args), null, args)
    }

    fun callStaticMethod(
        clazz: Class<*>,
        methodName: String,
        parameterTypes: Array<Class<*>>,
        vararg args: Any?,
    ): Any? {
        return invoke(findMethodBestMatch(clazz, methodName, parameterTypes, args), null, args)
    }

    /**
     * 查找并 Hook 一个方法，等价于旧 API 的 `findAndHookMethod`。
     * 最后一个参数必须是 [XC_MethodHook]，其前为参数类型（`Class` 或类名字符串）。
     */
    fun findAndHookMethod(
        clazz: Class<*>,
        methodName: String,
        vararg parameterTypesAndCallback: Any?,
    ): XC_MethodHook.Unhook {
        val callback = parameterTypesAndCallback.lastOrNull() as? XC_MethodHook
            ?: throw IllegalArgumentException("findAndHookMethod 的最后一个参数必须是 XC_MethodHook")
        val types = parameterTypesAndCallback.dropLast(1).toTypedArray()
        val method = findMethodExact(clazz, methodName, *types)
        return XposedBridge.hookMethod(method, callback)
    }

    fun findAndHookMethod(
        className: String,
        classLoader: ClassLoader?,
        methodName: String,
        vararg parameterTypesAndCallback: Any?,
    ): XC_MethodHook.Unhook {
        return findAndHookMethod(findClass(className, classLoader), methodName, *parameterTypesAndCallback)
    }

    private fun invoke(method: Method, obj: Any?, args: Array<out Any?>): Any? {
        return try {
            method.invoke(obj, *args)
        } catch (e: IllegalAccessException) {
            XposedBridge.log(e)
            throw IllegalAccessError(e.message)
        } catch (e: InvocationTargetException) {
            throw InvocationTargetError(e.cause)
        }
    }

    private fun findMethodBestMatch(
        clazz: Class<*>,
        methodName: String,
        parameterTypes: Array<Class<*>>?,
        args: Array<out Any?>,
    ): Method {
        val types: Array<out Class<*>?> = parameterTypes ?: Array(args.size) { args[it]?.javaClass }

        // 精确签名优先，避免同名重载被错误匹配。
        runCatching { return findMethodExact(clazz, methodName, *types) }

        var bestMatch: Method? = null
        var current: Class<*>? = clazz
        while (current != null) {
            for (method in current.declaredMethods) {
                if (method.name != methodName) continue
                val methodTypes = method.parameterTypes
                if (methodTypes.size != types.size) continue
                if (!isAssignable(types, methodTypes)) continue
                if (bestMatch == null || matchScore(methodTypes, types) > matchScore(bestMatch.parameterTypes, types)) {
                    bestMatch = method
                }
            }
            current = current.superclass
        }

        return bestMatch?.apply { isAccessible = true }
            ?: throw NoSuchMethodError("$clazz#$methodName(${types.joinToString(",")})")
    }

    private fun matchScore(methodTypes: Array<out Class<*>?>, argTypes: Array<out Class<*>?>): Int {
        var score = 0
        for (index in methodTypes.indices) {
            if (methodTypes[index] == argTypes[index]) score += 2
        }
        return score
    }

    private fun isAssignable(from: Array<out Class<*>?>, to: Array<out Class<*>?>): Boolean {
        if (from.size != to.size) return false
        for (index in from.indices) {
            if (!isAssignable(from[index], to[index])) return false
        }
        return true
    }

    private fun isAssignable(from: Class<*>?, to: Class<*>?): Boolean {
        if (from == null || to == null) return true // null 视为通配，与旧 API 的模糊匹配一致
        if (from == to) return true
        if (to.isAssignableFrom(from)) return true
        BOXED[from]?.let { if (it == to) return true }
        return WIDENING[from]?.contains(to) == true
    }

    private fun toClass(parameterType: Any?, classLoader: ClassLoader?): Class<*> {
        return when (parameterType) {
            is Class<*> -> parameterType
            is String -> {
                val primitive = PRIMITIVES[parameterType]
                if (primitive != null) primitive else findClass(parameterType, classLoader)
            }
            else -> throw IllegalArgumentException("参数类型必须是 Class 或类名字符串，收到：$parameterType")
        }
    }

    private fun normalizeClassName(className: String): String {
        if (className.startsWith("L") && className.endsWith(";")) {
            return className.substring(1, className.length - 1).replace('/', '.')
        }
        return className
    }

    private val PRIMITIVES: Map<String, Class<*>> = mapOf(
        "boolean" to java.lang.Boolean.TYPE,
        "byte" to java.lang.Byte.TYPE,
        "char" to java.lang.Character.TYPE,
        "short" to java.lang.Short.TYPE,
        "int" to java.lang.Integer.TYPE,
        "long" to java.lang.Long.TYPE,
        "float" to java.lang.Float.TYPE,
        "double" to java.lang.Double.TYPE,
        "void" to java.lang.Void.TYPE,
    )

    private val BOXED: Map<Class<*>, Class<*>> = mapOf(
        java.lang.Boolean::class.java to java.lang.Boolean.TYPE,
        java.lang.Byte::class.java to java.lang.Byte.TYPE,
        java.lang.Character::class.java to java.lang.Character.TYPE,
        java.lang.Short::class.java to java.lang.Short.TYPE,
        java.lang.Integer::class.java to java.lang.Integer.TYPE,
        java.lang.Long::class.java to java.lang.Long.TYPE,
        java.lang.Float::class.java to java.lang.Float.TYPE,
        java.lang.Double::class.java to java.lang.Double.TYPE,
    )

    private val WIDENING: Map<Class<*>, Set<Class<*>>> = mapOf(
        java.lang.Byte.TYPE to setOf(java.lang.Short.TYPE, java.lang.Integer.TYPE, java.lang.Long.TYPE, java.lang.Float.TYPE, java.lang.Double.TYPE),
        java.lang.Short.TYPE to setOf(java.lang.Integer.TYPE, java.lang.Long.TYPE, java.lang.Float.TYPE, java.lang.Double.TYPE),
        java.lang.Character.TYPE to setOf(java.lang.Integer.TYPE, java.lang.Long.TYPE, java.lang.Float.TYPE, java.lang.Double.TYPE),
        java.lang.Integer.TYPE to setOf(java.lang.Long.TYPE, java.lang.Float.TYPE, java.lang.Double.TYPE),
        java.lang.Long.TYPE to setOf(java.lang.Float.TYPE, java.lang.Double.TYPE),
        java.lang.Float.TYPE to setOf(java.lang.Double.TYPE),
        java.lang.Byte::class.java to setOf(java.lang.Short.TYPE, java.lang.Integer.TYPE, java.lang.Long.TYPE, java.lang.Float.TYPE, java.lang.Double.TYPE),
        java.lang.Short::class.java to setOf(java.lang.Integer.TYPE, java.lang.Long.TYPE, java.lang.Float.TYPE, java.lang.Double.TYPE),
        java.lang.Character::class.java to setOf(java.lang.Integer.TYPE, java.lang.Long.TYPE, java.lang.Float.TYPE, java.lang.Double.TYPE),
        java.lang.Integer::class.java to setOf(java.lang.Long.TYPE, java.lang.Float.TYPE, java.lang.Double.TYPE),
        java.lang.Long::class.java to setOf(java.lang.Float.TYPE, java.lang.Double.TYPE),
        java.lang.Float::class.java to setOf(java.lang.Double.TYPE),
    )

    /** 与原方法内部抛出异常的包装类型保持一致。 */
    class InvocationTargetError(cause: Throwable?) : Error(cause)
}
