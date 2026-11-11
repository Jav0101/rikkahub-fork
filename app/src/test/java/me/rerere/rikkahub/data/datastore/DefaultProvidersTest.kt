package me.rerere.rikkahub.data.datastore

import me.rerere.ai.provider.ProviderSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DefaultProvidersTest {
    @Test
    fun `default providers should include vercel ai gateway with expected balance config`() {
        val vercelProviders = DEFAULT_PROVIDERS
            .filterIsInstance<ProviderSetting.OpenAI>()
            .filter { it.name == "Vercel AI Gateway" }

        assertEquals(1, vercelProviders.size)

        val provider = vercelProviders.single()
        assertEquals("https://ai-gateway.vercel.sh/v1", provider.baseUrl)
        // 3.2.0 起默认提供商一律默认开启；这条断言原来写的是 false，上游改配置时漏改了测试
        assertTrue(provider.enabled)
        assertTrue(provider.builtIn)
        assertTrue(provider.quotaQuery.enabled)
        assertEquals("{{baseUrl}}/credits", provider.quotaQuery.url)
        assertEquals("balance", provider.quotaQuery.resultPath)
    }
}
