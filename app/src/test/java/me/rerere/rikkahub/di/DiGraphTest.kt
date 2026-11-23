package me.rerere.rikkahub.di

import android.content.Context
import org.junit.Assert.assertTrue
import org.junit.Test
import org.koin.core.annotation.KoinInternalApi
import org.koin.core.module.Module
import org.koin.ext.getFullName
import kotlin.reflect.KClass
import kotlin.reflect.KVisibility
import kotlin.reflect.full.primaryConstructor
import kotlin.reflect.full.valueParameters

/**
 * DI 装配静态检查。
 *
 * Koin 的 `get()` 是运行时按类型解析，编译期和普通单测都拦不住"绑了接口却按具体类取"
 * 或"构造参数类型根本没绑"这两类错误——它们只会在真机启动时抛 NoDefinitionFoundException。
 * 这里静态遍历所有 Koin 定义，把每个定义类公开构造函数的参数类型与已绑定的类型集合对账。
 *
 * 判定用精确匹配而不是子串匹配：绑了 RecallVector 却有人注入 RecallVectorStore，
 * 子串匹配会误判为"已绑定"，精确匹配才能报出来。
 *
 * Module.mappings 是 Koin 内部 API（没有公开的定义枚举入口），所以这里显式 opt-in：
 * 这是一处刻意依赖框架内部结构换取"启动前拦住 DI 错误"的检查。
 */
@OptIn(KoinInternalApi::class)
class DiGraphTest {

    private val modules = listOf(appModule, viewModelModule, dataSourceModule, repositoryModule)

    /** 由平台/框架提供，不在 Koin 模块里声明 */
    private val platformTypes = setOf(
        Context::class.getFullName(),
        String::class.getFullName(),
        Int::class.getFullName(),
        Long::class.getFullName(),
        Double::class.getFullName(),
        Boolean::class.getFullName(),
        Float::class.getFullName(),
    )

    /** 集合/惰性等容器类型不参与对账（Koin 自己在运行时按元素类型解析） */
    private val containerTypes = setOf(
        "kotlin.collections.List",
        "kotlin.collections.Set",
        "kotlin.collections.Map",
        "kotlin.collections.Collection",
        "kotlin.Lazy",
    )

    @Test
    fun everyConstructorDependencyIsBound() {
        val bound = boundTypeNames()
        val missing = mutableListOf<String>()

        for (module in modules) {
            for ((_, factory) in module.mappings) {
                val definition = factory.beanDefinition
                val primary = definition.primaryType
                for (constructor in primary.constructors.filter { it.visibility == KVisibility.PUBLIC }) {
                    for (parameter in constructor.valueParameters) {
                        // 有默认值的参数允许不绑定
                        if (parameter.isOptional) continue
                        val parameterClass = parameter.type.classifier as? KClass<*> ?: continue
                        val name = parameterClass.getFullName()
                        if (name in containerTypes) continue
                        if (name in bound || name in platformTypes) continue
                        missing += "${primary.getFullName()} 依赖 ${name}" +
                            "（参数 '${parameter.name}'）未在 Koin 中绑定"
                    }
                }
            }
        }

        assertTrue(
            "Koin 依赖未绑定：\n" + missing.joinToString("\n") { "  - $it" },
            missing.isEmpty(),
        )
    }

    @Test
    fun vectorRecallDependenciesAreBound() {
        val bound = boundTypeNames()
        val required = listOf(
            "me.rerere.rikkahub.data.ai.OnnxEmbedder",
            "me.rerere.rikkahub.data.ai.RecallVector",
            "me.rerere.rikkahub.data.ai.RecallVectorStore",
            "me.rerere.rikkahub.AppScope",
        )
        val notBound = required.filter { it !in bound }
        assertTrue(
            "向量检索相关类型未绑定：$notBound",
            notBound.isEmpty(),
        )
    }

    private fun boundTypeNames(): Set<String> {
        val names = mutableSetOf<String>()
        for (module in modules) {
            for ((_, factory) in module.mappings) {
                val definition = factory.beanDefinition
                names += definition.primaryType.getFullName()
                definition.secondaryTypes.forEach { names += it.getFullName() }
            }
        }
        return names
    }
}
