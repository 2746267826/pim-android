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
    fun q04SyntheticNestedDomainConfigRejected() {
        val nestedTrue = violationsOf(
            parseSynthetic(
                """<network-security-config>""" +
                    """<base-config cleartextTrafficPermitted="false"><trust-anchors>""" +
                    """<certificates src="system" /><certificates src="user" /></trust-anchors></base-config>""" +
                    """<domain-config cleartextTrafficPermitted="true">""" +
                    """<domain includeSubdomains="false">127.0.0.1</domain>""" +
                    """<domain includeSubdomains="false">10.0.2.2</domain>""" +
                    """<domain-config cleartextTrafficPermitted="true">""" +
                    """<domain includeSubdomains="false">localhost</domain></domain-config>""" +
                    """<domain includeSubdomains="false">::1</domain>""" +
                    """</domain-config></network-security-config>"""
            )
        )
        assertTrue(
            "nested domain-config (parent true) must be rejected as nested-domain-config, got $nestedTrue",
            nestedTrue.any { it.contains("nested-domain-config") }
        )

        val nestedInconsistent = violationsOf(
            parseSynthetic(
                """<network-security-config>""" +
                    """<base-config cleartextTrafficPermitted="false"><trust-anchors>""" +
                    """<certificates src="system" /><certificates src="user" /></trust-anchors></base-config>""" +
                    """<domain-config cleartextTrafficPermitted="true">""" +
                    """<domain includeSubdomains="false">127.0.0.1</domain>""" +
                    """<domain includeSubdomains="false">10.0.2.2</domain>""" +
                    """<domain-config cleartextTrafficPermitted="false">""" +
                    """<domain includeSubdomains="false">localhost</domain></domain-config>""" +
                    """<domain includeSubdomains="false">::1</domain>""" +
                    """</domain-config></network-security-config>"""
            )
        )
        assertTrue(
            "nested domain-config (inconsistent) must be rejected as nested-domain-config, got $nestedInconsistent",
            nestedInconsistent.any { it.contains("nested-domain-config") }
        )
    }

    @Test
    fun q04SyntheticDuplicateDomainRejected() {
        val violations = violationsOf(
            parseSynthetic(
                """<network-security-config>""" +
                    """<base-config cleartextTrafficPermitted="false"><trust-anchors>""" +
                    """<certificates src="system" /><certificates src="user" /></trust-anchors></base-config>""" +
                    """<domain-config cleartextTrafficPermitted="true">""" +
                    """<domain includeSubdomains="false">127.0.0.1</domain>""" +
                    """<domain includeSubdomains="false">10.0.2.2</domain>""" +
                    """<domain includeSubdomains="false">localhost</domain>""" +
                    """<domain includeSubdomains="false">localhost</domain>""" +
                    """<domain includeSubdomains="false">::1</domain>""" +
                    """</domain-config></network-security-config>"""
            )
        )
        assertTrue(
            "duplicate domain must be rejected as duplicate-domain, got $violations",
            violations.any { it.contains("duplicate-domain") }
        )
    }

    @Test
    fun q04SyntheticUnknownElementRejected() {
        val violations = violationsOf(
            parseSynthetic(
                """<network-security-config>""" +
                    """<base-config cleartextTrafficPermitted="false"><trust-anchors>""" +
                    """<certificates src="system" /><certificates src="user" /></trust-anchors></base-config>""" +
                    """<domain-config cleartextTrafficPermitted="true">""" +
                    """<domain includeSubdomains="false">127.0.0.1</domain>""" +
                    """<domain includeSubdomains="false">10.0.2.2</domain>""" +
                    """<domain includeSubdomains="false">localhost</domain>""" +
                    """<domain includeSubdomains="false">::1</domain>""" +
                    """<q04bogus>ignored</q04bogus>""" +
                    """</domain-config></network-security-config>"""
            )
        )
        assertTrue(
            "unknown element must be rejected as unknown-element:q04bogus, got $violations",
            violations.any { it.contains("unknown-element") && it.contains("q04bogus") }
        )
    }

    @Test
    fun q04SyntheticEmptyDomainTrustAnchorsRejected() {
        val violations = violationsOf(
            parseSynthetic(
                """<network-security-config>""" +
                    """<base-config cleartextTrafficPermitted="false"><trust-anchors>""" +
                    """<certificates src="system" /><certificates src="user" /></trust-anchors></base-config>""" +
                    """<domain-config cleartextTrafficPermitted="true">""" +
                    """<trust-anchors></trust-anchors>""" +
                    """<domain includeSubdomains="false">127.0.0.1</domain>""" +
                    """<domain includeSubdomains="false">10.0.2.2</domain>""" +
                    """<domain includeSubdomains="false">localhost</domain>""" +
                    """<domain includeSubdomains="false">::1</domain>""" +
                    """</domain-config></network-security-config>"""
            )
        )
        assertTrue(
            "empty domain trust-anchors must be rejected as domain-trust-anchors-empty, got $violations",
            violations.any { it.contains("domain-trust-anchors-empty") }
        )
    }

    @Test
    fun q04CompiledTextMutationsRejected() {
        val compiled = compiledConfigText()
        assertTrue(
            "compiled text must contain a domain-config end tag to mutate",
            compiled.contains("</domain-config>")
        )

        val emptyTrust = compiled.replace(
            "</domain-config>",
            "<trust-anchors></trust-anchors></domain-config>"
        )
        assertTrue("empty domain trust mutation must change compiled text", emptyTrust != compiled)
        val emptyTrustViolations = violationsOf(parseSynthetic(emptyTrust))
        assertTrue(
            "compiled-text empty domain trust-anchors must be rejected as domain-trust-anchors-empty, got $emptyTrustViolations",
            emptyTrustViolations.any { it.contains("domain-trust-anchors-empty") }
        )

        val nested = compiled.replace(
            "</domain-config>",
            """<domain-config cleartextTrafficPermitted="true">""" +
                """<domain includeSubdomains="false">localhost</domain></domain-config></domain-config>"""
        )
        assertTrue("nested mutation must change compiled text", nested != compiled)
        val nestedViolations = violationsOf(parseSynthetic(nested))
        assertTrue(
            "compiled-text nested domain-config must be rejected as nested-domain-config, got $nestedViolations",
            nestedViolations.any { it.contains("nested-domain-config") }
        )

        val certSourceMutated = compiled.replace("src=\"user\"", "src=\"*\"")
        assertTrue("cert source mutation must change compiled text", certSourceMutated != compiled)
        val certSourceViolations = violationsOf(parseSynthetic(certSourceMutated))
        assertTrue(
            "compiled-text cert source mutation must be rejected as trust-anchors, got $certSourceViolations",
            certSourceViolations.any { it.contains("trust-anchors") }
        )

        val subdomainFlipped = compiled.replace(
            "includeSubdomains=\"false\"",
            "includeSubdomains=\"true\""
        )
        assertTrue("includeSubdomains flip must change compiled text", subdomainFlipped != compiled)
        val subdomainViolations = violationsOf(parseSynthetic(subdomainFlipped))
        assertTrue(
            "compiled-text includeSubdomains flip must be rejected as include-subdomains, got $subdomainViolations",
            subdomainViolations.any { it.contains("include-subdomains") }
        )

        val domainTrust = compiled.replace(
            "</domain-config>",
            """<trust-anchors><certificates src="user" /></trust-anchors></domain-config>"""
        )
        assertTrue("domain trust injection must change compiled text", domainTrust != compiled)
        val domainTrustViolations = violationsOf(parseSynthetic(domainTrust))
        assertTrue(
            "compiled-text domain trust-anchors must be rejected as domain-trust-anchors, got $domainTrustViolations",
            domainTrustViolations.any { it.contains("domain-trust-anchors") }
        )
    }

    @Test
    fun q04AllNetworkSecurityConfigVariantsClean() {
        val variantFields = Class.forName("com.pim.app.R\$xml").fields
            .filter { it.name.startsWith("network_security_config") }
        assertTrue(
            "default network_security_config field must be enumerated, got ${variantFields.map { it.name }}",
            variantFields.any { it.name == "network_security_config" }
        )
        for (field in variantFields) {
            val resId = field.getInt(null)
            val resourceName = context.resources.getResourceName(resId)
            val parsed = parseNetworkSecurityConfig(context.resources.getXml(resId))
            val violations = violationsOf(parsed)
            assertTrue(
                "variant $resourceName must pass, got $violations",
                violations.isEmpty()
            )
        }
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

    private fun compiledConfigText(): String {
        val parser = context.resources.getXml(R.xml.network_security_config)
        val out = StringBuilder()
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    out.append('<').append(parser.name)
                    for (index in 0 until parser.attributeCount) {
                        out.append(' ')
                            .append(parser.getAttributeName(index))
                            .append("=\"")
                            .append(parser.getAttributeValue(index))
                            .append('"')
                    }
                    out.append('>')
                }
                XmlPullParser.END_TAG -> out.append("</").append(parser.name).append('>')
                XmlPullParser.TEXT -> out.append(parser.text)
            }
            event = parser.next()
        }
        return out.toString()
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
        val domainTrustAnchors: List<String>,
        val hasNestedDomainConfig: Boolean,
        val duplicateDomains: List<String>,
        val unknownElements: List<String>,
        val hasEmptyDomainTrustAnchors: Boolean,
        val hasEmptyBaseTrustAnchors: Boolean,
        val baseTrustAnchorsPresent: Boolean,
        val hasDomainConfigMissingCleartext: Boolean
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
        if (parsed.hasNestedDomainConfig) {
            violations += "nested-domain-config: must be absent (single flat domain-config only)"
        }
        if (parsed.unknownElements.isNotEmpty()) {
            violations += "unknown-element: ${parsed.unknownElements}"
        }
        if (parsed.duplicateDomains.isNotEmpty()) {
            violations += "duplicate-domain: ${parsed.duplicateDomains}"
        }
        if (parsed.hasEmptyDomainTrustAnchors) {
            violations += "domain-trust-anchors-empty: domain trust-anchors without certificates"
        }
        if (parsed.hasEmptyBaseTrustAnchors) {
            violations += "trust-anchors-empty: base trust-anchors without certificates"
        }
        if (!parsed.baseTrustAnchorsPresent) {
            violations += "trust-anchors: missing in base-config"
        }
        if (parsed.hasDomainConfigMissingCleartext) {
            violations += "domain-config-cleartext: every domain-config must declare it explicitly"
        }
        return violations
    }

    private fun parseNetworkSecurityConfig(parser: XmlPullParser): ParsedNetworkSecurityConfig {
        var rootElement: String? = null
        val baseFrames = mutableListOf<BaseFrame>()
        val topDomainFrames = mutableListOf<DomainFrame>()
        val allDomainFrames = mutableListOf<DomainFrame>()
        var hasDebugOverrides = false
        var hasNestedDomainConfig = false
        val unknownElements = mutableListOf<String>()
        val stack = mutableListOf<Any>()

        fun cleartextAttribute(): Boolean? =
            attributeValue(parser, "cleartextTrafficPermitted")?.lowercase(Locale.ROOT)
                ?.toBooleanStrictOrNull()

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> {
                    val name = parser.name
                    if (name == "debug-overrides") {
                        hasDebugOverrides = true
                    }
                    if (rootElement == null) {
                        rootElement = name
                        stack += if (name == "network-security-config") RootFrame() else UnknownFrame()
                    } else {
                        when (val top = stack.lastOrNull()) {
                            is RootFrame -> when (name) {
                                "base-config" -> {
                                    val frame = BaseFrame(cleartext = cleartextAttribute())
                                    baseFrames += frame
                                    stack += frame
                                }
                                "domain-config" -> {
                                    val frame = DomainFrame(cleartext = cleartextAttribute())
                                    topDomainFrames += frame
                                    allDomainFrames += frame
                                    stack += frame
                                }
                                "debug-overrides" -> stack += DebugFrame()
                                else -> {
                                    unknownElements += name
                                    stack += UnknownFrame()
                                }
                            }
                            is BaseFrame -> when (name) {
                                "trust-anchors" -> {
                                    top.trustElements++
                                    stack += TrustFrame(base = top, domain = null)
                                }
                                else -> {
                                    unknownElements += name
                                    stack += UnknownFrame()
                                }
                            }
                            is DomainFrame -> when (name) {
                                "domain" -> {
                                    val includeSubdomains =
                                        attributeValue(parser, "includeSubdomains")?.lowercase(Locale.ROOT)
                                            ?.toBooleanStrictOrNull()
                                    val host = parser.nextText().trim().lowercase(Locale.ROOT)
                                    top.entries += DomainEntry(host, includeSubdomains)
                                }
                                "trust-anchors" -> {
                                    top.trustElements++
                                    stack += TrustFrame(base = null, domain = top)
                                }
                                "domain-config" -> {
                                    hasNestedDomainConfig = true
                                    val frame = DomainFrame(cleartext = cleartextAttribute())
                                    allDomainFrames += frame
                                    stack += frame
                                }
                                else -> {
                                    unknownElements += name
                                    stack += UnknownFrame()
                                }
                            }
                            is TrustFrame -> when (name) {
                                "certificates" -> {
                                    top.certCount++
                                    val src = attributeValue(parser, "src")
                                    if (src != null) {
                                        top.base?.anchors?.add(src)
                                        top.domain?.anchors?.add(src)
                                    }
                                    stack += LeafFrame()
                                }
                                else -> {
                                    unknownElements += name
                                    stack += UnknownFrame()
                                }
                            }
                            is DebugFrame -> when (name) {
                                "trust-anchors" -> stack += TrustFrame(base = null, domain = null)
                                else -> {
                                    unknownElements += name
                                    stack += UnknownFrame()
                                }
                            }
                            else -> stack += UnknownFrame()
                        }
                    }
                }
                XmlPullParser.END_TAG -> {
                    val top = stack.lastOrNull()
                    if (top is TrustFrame && top.certCount == 0) {
                        top.base?.let { it.emptyTrustElements++ }
                        top.domain?.let { it.emptyTrustElements++ }
                    }
                    if (stack.isNotEmpty()) {
                        stack.removeAt(stack.lastIndex)
                    }
                }
            }
            event = parser.next()
        }
        val cleartextEntries = topDomainFrames
            .filter { it.cleartext == true }
            .flatMap { it.entries }
        val allTopEntries = topDomainFrames.flatMap { it.entries }
        return ParsedNetworkSecurityConfig(
            rootElement = rootElement,
            baseConfigCount = baseFrames.size,
            baseCleartextPermitted = baseFrames.firstOrNull()?.cleartext,
            baseTrustAnchors = baseFrames.flatMap { it.anchors },
            hasDebugOverrides = hasDebugOverrides,
            cleartextDomains = cleartextEntries.map { it.host }.toSet(),
            cleartextSubdomainFlags = cleartextEntries.associate { it.host to it.includeSubdomains },
            domainTrustAnchors = topDomainFrames.flatMap { it.anchors },
            hasNestedDomainConfig = hasNestedDomainConfig,
            duplicateDomains = allTopEntries.groupingBy { it.host }.eachCount()
                .filterValues { it > 1 }.keys.sorted(),
            unknownElements = unknownElements,
            hasEmptyDomainTrustAnchors = allDomainFrames.any { it.emptyTrustElements > 0 },
            hasEmptyBaseTrustAnchors = baseFrames.any { it.emptyTrustElements > 0 },
            baseTrustAnchorsPresent = baseFrames.any { it.trustElements > 0 },
            hasDomainConfigMissingCleartext = topDomainFrames.any { it.cleartext == null }
        )
    }

    private class BaseFrame(
        var cleartext: Boolean?,
        val anchors: MutableList<String> = mutableListOf(),
        var trustElements: Int = 0,
        var emptyTrustElements: Int = 0
    )

    private class DomainFrame(
        var cleartext: Boolean?,
        val entries: MutableList<DomainEntry> = mutableListOf(),
        val anchors: MutableList<String> = mutableListOf(),
        var trustElements: Int = 0,
        var emptyTrustElements: Int = 0
    )

    private class DomainEntry(val host: String, val includeSubdomains: Boolean?)

    private class TrustFrame(val base: BaseFrame?, val domain: DomainFrame?, var certCount: Int = 0)

    private class RootFrame

    private class DebugFrame

    private class UnknownFrame

    private class LeafFrame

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
