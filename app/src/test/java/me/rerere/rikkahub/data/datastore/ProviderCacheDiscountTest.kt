package me.rerere.rikkahub.data.datastore

import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkahub.utils.JsonInstant
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * `cacheHitDiscount` 是加在 `ProviderSetting` 上的新字段，要穿过三层：
 * kotlinx 序列化 → `copyProvider` → `normalized()`。任何一层把它按默认值重建，
 * 用户关掉开关、切个页面回来就又变回开启。
 */
class ProviderCacheDiscountTest {

    @Test
    fun `cache discount survives the settings json round trip`() {
        val settings = Settings(
            providers = listOf(ProviderSetting.OpenAI(name = "relay", cacheHitDiscount = false))
        )

        val decoded = JsonInstant.decodeFromString<Settings>(JsonInstant.encodeToString(settings))

        assertFalse(
            "关掉的开关在落盘往返里被还原成默认值",
            (decoded.providers.single() as ProviderSetting.OpenAI).cacheHitDiscount,
        )
    }

    @Test
    fun `default is off`() {
        // 给缓存折扣的供应商是少数，默认按全价算：精简发送才不白花钱
        val provider = ProviderSetting.OpenAI()
        assertFalse(provider.cacheHitDiscount)
    }

    @Test
    fun `copyProvider keeps the flag`() {
        val provider = ProviderSetting.OpenAI(cacheHitDiscount = false)

        val copy = provider.copyProvider(models = emptyList()) as ProviderSetting.OpenAI

        assertFalse(copy.cacheHitDiscount)
    }

    @Test
    fun `normalized keeps the flag`() {
        // normalized() 会补上内置 provider，所以要按 id 找自己那条
        val provider = ProviderSetting.OpenAI(cacheHitDiscount = false)
        val settings = Settings(providers = listOf(provider))

        val normalized = settings.normalized()

        assertFalse((normalized.providers.single { it.id == provider.id } as ProviderSetting.OpenAI).cacheHitDiscount)
    }
}
