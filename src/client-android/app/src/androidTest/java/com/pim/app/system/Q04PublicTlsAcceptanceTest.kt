package com.pim.app.system

import android.content.pm.ApplicationInfo
import android.security.NetworkSecurityPolicy
import android.util.Xml
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.pim.app.R
import java.io.StringReader
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.xmlpull.v1.XmlPullParser

/**
 * Q04 公共 TLS 验收（WO-Q04-PUBLIC-TLS 首片）：在 API 34 stable connected 通道解析
 * 编译后的 [R.xml.network_security_config] 与 [ApplicationInfo]，并用平台
 * [NetworkSecurityPolicy] runtime 读回同一策略。
 *
 * 同一个受限解析器先自检合成 XML：Good 夹具必须通过，remote-cleartext、
 * trust-all、debug-overrides、`includeSubdomains=true` 与域级 trust-anchors
 * 变异必须被具名拒绝，随后才接真实编译资源，避免空断言。允许明文的域必须恰为
 * 四个本地域且全部 `includeSubdomains=false`（精确匹配同一解析器与真实资源断言共用
 * 同一 violations 辅助）。真机安装用户 CA、证书到期、主机名不符、私有 CA 服务器与 OEM
 * 系统差异不在本用例范围，保持 NOT-VERIFIED；本用例不依赖麦克风/相机/IME/
 * 定位，不是 `@RequiresDevice`，stable 通道必须全绿。
 *
 * 证据边界：`NetworkSecurityPolicy.isCleartextTrafficPermitted()` 无参重载只聚合默认
 * （base）策略是否拒绝，不逐域证明；逐域允许/拒绝以 hostname 重载为准。CI 成功日志只
 * 可见套件汇总与 job 状态，具名断言消息仅在失败时可见，不承诺逐用例成功日志。
 */
@RunWith(AndroidJUnit4::class)
class Q04PublicTlsAcceptanceTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test
    fun q04SyntheticGoodFixturePassesSameParser() {
        val parsed = parseSynthetic(syntheticXml())
        val violations = violationsOf(parsed)
        assertTrue("synthetic good fixture must pass, got $violations", violations.isEmpty())
        assertEquals(false, parsed.baseCleartextPermitted)
        assertEquals(setOf("system", "user"), parsed.baseTrustAnchors.toSet())
        assertEquals(ALLOWED_CLEARTEXT_DOMAINS, parsed.cleartextDomains)
        assertEquals(EXPECTED_SUBDOMAIN_FLAGS, parsed.cleartextSubdomainFlags)
        assertTrue(
            "domain-level trust anchors must be absent, got ${parsed.domainTrustAnchors}",
            parsed.domainTrustAnchors.isEmpty()
        )
        assertFalse(parsed.hasDebugOverrides)
    }

    @Test
    fun q04SyntheticRemoteCleartextMutationsRejected() {
        val baseOpen = violationsOf(parseSynthetic(syntheticXml(baseCleartextPermitted = true)))
        assertTrue(
            "remote-cleartext base mutation must be rejected, got $baseOpen",
            baseOpen.any { it.contains("base-cleartext") }
        )

        val remoteDomain = violationsOf(
            parseSynthetic(syntheticXml(domains = LOCAL_DOMAINS + "example.com"))
        )
        assertTrue(
            "remote-cleartext domain mutation must be rejected, got $remoteDomain",
            remoteDomain.any { it.contains("cleartext-domains") }
        )

        val subdomainOpen = violationsOf(
            parseSynthetic(syntheticXml(subdomainDomains = setOf("localhost")))
        )
        assertTrue(
            "includeSubdomains=true mutation must be rejected, got $subdomainOpen",
            subdomainOpen.any { it.contains("include-subdomains") }
        )
    }

    @Test
    fun q04SyntheticTrustAllAndDebugOverridesRejected() {
        val trustAll = violationsOf(parseSynthetic(syntheticXml(trustAnchors = listOf("*"))))
        assertTrue(
            "trust-all mutation must be rejected, got $trustAll",
            trustAll.any { it.contains("trust-anchors") }
        )

        val userOnly = violationsOf(parseSynthetic(syntheticXml(trustAnchors = listOf("user"))))
        assertTrue(
            "missing-system trust mutation must be rejected, got $userOnly",
            userOnly.any { it.contains("trust-anchors") }
        )

        val debugOverrides = violationsOf(parseSynthetic(syntheticXml(includeDebugOverrides = true)))
        assertTrue(
            "debug-overrides mutation must be rejected, got $debugOverrides",
            debugOverrides.any { it.contains("debug-overrides") }
        )

        val domainUserAnchor = violationsOf(
            parseSynthetic(syntheticXml(domainTrustAnchors = listOf("user")))
        )
        assertTrue(
            "domain-level user trust anchor must be rejected, got $domainUserAnchor",
            domainUserAnchor.any { it.contains("domain-trust-anchors") }
        )

        val domainExtraAnchor = violationsOf(
            parseSynthetic(syntheticXml(domainTrustAnchors = listOf("@raw/q04_extra")))
        )
        assertTrue(
            "domain-level extra trust anchor must be rejected, got $domainExtraAnchor",
            domainExtraAnchor.any { it.contains("domain-trust-anchors") }
        )
    }

    @Test
    fun q04CompiledNetworkSecurityConfigAndApplicationInfo() {
        assertEquals("com.pim.app", context.packageName)
        assertEquals(
            "com.pim.app:xml/network_security_config",
            context.resources.getResourceName(R.xml.network_security_config)
        )

        val appInfo = context.packageManager.getApplicationInfo(context.packageName, 0)
        assertTrue(
            "targetSdk must be in the cleartext-default-deny regime (>=28), got ${appInfo.targetSdkVersion}",
            appInfo.targetSdkVersion >= 28
        )
        assertFalse(
            "manifest usesCleartextTraffic must remain false",
            (appInfo.flags and ApplicationInfo.FLAG_USES_CLEARTEXT_TRAFFIC) != 0
        )

        val parsed = parseNetworkSecurityConfig(
            context.resources.getXml(R.xml.network_security_config)
        )
        val violations = violationsOf(parsed)
        assertTrue("compiled network_security_config must pass, got $violations", violations.isEmpty())
        assertEquals("network-security-config", parsed.rootElement)
        assertEquals(false, parsed.baseCleartextPermitted)
        assertEquals(2, parsed.baseTrustAnchors.size)
        assertEquals(setOf("system", "user"), parsed.baseTrustAnchors.toSet())
        assertFalse("debug-overrides must be absent", parsed.hasDebugOverrides)
        assertEquals(ALLOWED_CLEARTEXT_DOMAINS, parsed.cleartextDomains)
        assertEquals(EXPECTED_SUBDOMAIN_FLAGS, parsed.cleartextSubdomainFlags)
        assertTrue(
            "domain-level trust anchors must be absent, got ${parsed.domainTrustAnchors}",
            parsed.domainTrustAnchors.isEmpty()
        )
    }

    @Test
    fun q04RuntimePolicyRejectsRemoteAndAllowsOnlyLocalDevHosts() {
        val policy = NetworkSecurityPolicy.getInstance()
        // Aggregate default-policy read-back only: proves the base/default policy
        // denies cleartext; per-host decisions below use the hostname overload.
        assertFalse(
            "default (no-host) cleartext must be denied",
            policy.isCleartextTrafficPermitted()
        )
        for (host in LOCAL_DOMAINS) {
            assertTrue("local dev host must allow cleartext: $host", policy.isCleartextTrafficPermitted(host))
        }
        val remoteHosts = listOf(
            // Subdomains of the exact local domains must deny (includeSubdomains=false)
            "api.localhost",
            "nested.api.localhost",
            // Remote DNS
            "example.com",
            "pim-api.example.com",
            "notlocalhost.example.com",
            "localhost.evil.example",
            // Remote / neighbouring IPv4 (incl. LAN and loopback neighbours)
            "8.8.8.8",
            "1.1.1.1",
            "192.168.1.10",
            "172.16.0.5",
            "10.0.2.3",
            "127.0.0.2",
            "0.0.0.0",
            // Remote IPv6
            "2001:db8::1",
            "2606:4700:4700::1111",
            "::2"
        )
        for (host in remoteHosts) {
            assertFalse("remote host must deny cleartext: $host", policy.isCleartextTrafficPermitted(host))
        }
    }

    private fun parseSynthetic(xml: String): ParsedNetworkSecurityConfig {
        val parser = Xml.newPullParser()
        parser.setInput(StringReader(xml))
        return parseNetworkSecurityConfig(parser)
    }

    private fun syntheticXml(
        baseCleartextPermitted: Boolean = false,
        trustAnchors: List<String> = listOf("system", "user"),
        domains: List<String> = LOCAL_DOMAINS,
        includeDebugOverrides: Boolean = false,
        subdomainDomains: Set<String> = emptySet(),
        domainTrustAnchors: List<String> = emptyList()
    ): String {
        val anchors = trustAnchors.joinToString("") { """<certificates src="$it" />""" }
        val domainTags = domains.joinToString("") {
            val includeSubdomains = it in subdomainDomains
            """<domain includeSubdomains="$includeSubdomains">$it</domain>"""
        }
        val domainAnchors = if (domainTrustAnchors.isEmpty()) {
            ""
        } else {
            val tags = domainTrustAnchors.joinToString("") { """<certificates src="$it" />""" }
            """<trust-anchors>$tags</trust-anchors>"""
        }
        val debugOverrides = if (includeDebugOverrides) {
            """<debug-overrides cleartextTrafficPermitted="true"><trust-anchors>""" +
                """<certificates src="user" /></trust-anchors></debug-overrides>"""
        } else {
            ""
        }
        return """<network-security-config>""" +
            """<base-config cleartextTrafficPermitted="$baseCleartextPermitted">""" +
            """<trust-anchors>$anchors</trust-anchors></base-config>""" +
            """<domain-config cleartextTrafficPermitted="true">$domainAnchors$domainTags</domain-config>""" +
            debugOverrides +
            """</network-security-config>"""
    }

    private data class ParsedNetworkSecurityConfig(
        val rootElement: String?,
        val baseConfigCount: Int,
        val baseCleartextPermitted: Boolean?,
        val baseTrustAnchors: List<String>,
        val hasDebugOverrides: Boolean,
        val cleartextDomains: Set<String>,
        val cleartextSubdomainFlags: Map<String, Boolean?>,
        val domainTrustAnchors: List<String>
    )

    private fun violationsOf(parsed: ParsedNetworkSecurityConfig): List<String> {
        val violations = mutableListOf<String>()
        if (parsed.rootElement != "network-security-config") {
            violations += "root: expected network-security-config, got ${parsed.rootElement}"
        }
        if (parsed.baseConfigCount != 1) {
            violations += "base-config: expected exactly one, got ${parsed.baseConfigCount}"
        }
        if (parsed.baseCleartextPermitted != false) {
            violations += "base-cleartext: expected false, got ${parsed.baseCleartextPermitted}"
        }
        if (parsed.baseTrustAnchors.size != 2 || parsed.baseTrustAnchors.toSet() != setOf("system", "user")) {
            violations += "trust-anchors: expected exactly [system, user], got ${parsed.baseTrustAnchors}"
        }
        if (parsed.hasDebugOverrides) {
            violations += "debug-overrides: must be absent"
        }
        if (parsed.cleartextDomains != ALLOWED_CLEARTEXT_DOMAINS) {
            violations +=
                "cleartext-domains: expected $ALLOWED_CLEARTEXT_DOMAINS, got ${parsed.cleartextDomains}"
        }
        if (parsed.cleartextSubdomainFlags != EXPECTED_SUBDOMAIN_FLAGS) {
            violations +=
                "include-subdomains: expected $EXPECTED_SUBDOMAIN_FLAGS, got ${parsed.cleartextSubdomainFlags}"
        }
        if (parsed.domainTrustAnchors.isNotEmpty()) {
            violations += "domain-trust-anchors: must be absent, got ${parsed.domainTrustAnchors}"
        }
        return violations
    }

    private fun parseNetworkSecurityConfig(parser: XmlPullParser): ParsedNetworkSecurityConfig {
        var rootElement: String? = null
        var baseConfigCount = 0
        var baseCleartextPermitted: Boolean? = null
        val baseTrustAnchors = mutableListOf<String>()
        var hasDebugOverrides = false
        val cleartextDomains = mutableSetOf<String>()
        val cleartextSubdomainFlags = mutableMapOf<String, Boolean?>()
        val domainTrustAnchors = mutableListOf<String>()

        var inBaseConfig = false
        var inBaseTrustAnchors = false
        var inDomainTrustAnchors = false
        var inDomainConfig = false
        var domainConfigCleartext: Boolean? = null

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    val name = parser.name
                    if (rootElement == null) {
                        rootElement = name
                    }
                    when (name) {
                        "base-config" -> {
                            baseConfigCount++
                            inBaseConfig = true
                            baseCleartextPermitted =
                                attributeValue(parser, "cleartextTrafficPermitted")?.lowercase(Locale.ROOT)
                                    ?.toBooleanStrictOrNull()
                        }
                        "trust-anchors" -> when {
                            inBaseConfig -> inBaseTrustAnchors = true
                            inDomainConfig -> inDomainTrustAnchors = true
                        }
                        "certificates" -> when {
                            inBaseTrustAnchors -> attributeValue(parser, "src")?.let { baseTrustAnchors += it }
                            inDomainTrustAnchors -> attributeValue(parser, "src")?.let { domainTrustAnchors += it }
                        }
                        "debug-overrides" -> hasDebugOverrides = true
                        "domain-config" -> {
                            inDomainConfig = true
                            domainConfigCleartext =
                                attributeValue(parser, "cleartextTrafficPermitted")?.lowercase(Locale.ROOT)
                                    ?.toBooleanStrictOrNull()
                        }
                        "domain" -> if (inDomainConfig) {
                            val includeSubdomains =
                                attributeValue(parser, "includeSubdomains")?.lowercase(Locale.ROOT)
                                    ?.toBooleanStrictOrNull()
                            val host = parser.nextText().trim().lowercase(Locale.ROOT)
                            if (domainConfigCleartext == true) {
                                cleartextDomains += host
                                cleartextSubdomainFlags[host] = includeSubdomains
                            }
                        }
                    }
                }
                XmlPullParser.END_TAG -> when (parser.name) {
                    "base-config" -> {
                        inBaseConfig = false
                        inBaseTrustAnchors = false
                    }
                    "trust-anchors" -> {
                        inBaseTrustAnchors = false
                        inDomainTrustAnchors = false
                    }
                    "domain-config" -> {
                        inDomainConfig = false
                        inDomainTrustAnchors = false
                        domainConfigCleartext = null
                    }
                }
            }
            event = parser.next()
        }
        return ParsedNetworkSecurityConfig(
            rootElement = rootElement,
            baseConfigCount = baseConfigCount,
            baseCleartextPermitted = baseCleartextPermitted,
            baseTrustAnchors = baseTrustAnchors,
            hasDebugOverrides = hasDebugOverrides,
            cleartextDomains = cleartextDomains,
            cleartextSubdomainFlags = cleartextSubdomainFlags,
            domainTrustAnchors = domainTrustAnchors
        )
    }

    private fun attributeValue(parser: XmlPullParser, localName: String): String? {
        for (index in 0 until parser.attributeCount) {
            if (parser.getAttributeName(index) == localName) {
                return parser.getAttributeValue(index)
            }
        }
        return null
    }

    private companion object {
        val LOCAL_DOMAINS = listOf("127.0.0.1", "10.0.2.2", "localhost", "::1")
        val ALLOWED_CLEARTEXT_DOMAINS: Set<String> = LOCAL_DOMAINS.toSet()
        val EXPECTED_SUBDOMAIN_FLAGS: Map<String, Boolean?> =
            LOCAL_DOMAINS.associateWith { false }
    }
}
