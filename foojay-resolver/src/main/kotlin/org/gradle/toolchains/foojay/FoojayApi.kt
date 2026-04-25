package org.gradle.toolchains.foojay

import org.gradle.api.GradleException
import org.gradle.jvm.toolchain.JavaLanguageVersion
import org.gradle.jvm.toolchain.JvmImplementation
import org.gradle.jvm.toolchain.JvmVendorSpec
import org.gradle.platform.Architecture
import org.gradle.platform.OperatingSystem
import java.io.BufferedReader
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets.UTF_8
import java.util.concurrent.TimeUnit.SECONDS

@Suppress("MagicNumber")
private val CONNECT_TIMEOUT = SECONDS.toMillis(10).toInt()

@Suppress("MagicNumber")
private val READ_TIMEOUT = SECONDS.toMillis(20).toInt()

internal const val DEFAULT_API_BASE_URL = "https://api.foojay.io/disco/v3.0"

/**
 * System / Gradle property that allows overriding the foojay Disco API base URL,
 * for example to route requests through a proxy, mirror, or artifact repository.
 *
 * The value should be the root URL of the Disco API (the part before `/distributions`
 * and `/packages`), e.g. `https://artifactory.example.com/foojay-disco/v3.0`.
 */
const val FOOJAY_API_BASE_URL_PROPERTY = "org.gradle.toolchains.foojay.baseUrl"

private const val DISTRIBUTIONS_PATH = "distributions"
private const val PACKAGES_PATH = "packages"

@Suppress("UnstableApiUsage")
class FoojayApi @JvmOverloads constructor(
    baseUrl: String = resolveDefaultBaseUrl()
) {

    private val baseUrl: String = baseUrl.trimEnd('/')

    private val distributions = mutableListOf<Distribution>()

    @Suppress("LongParameterList")
    fun toPackage(
        version: JavaLanguageVersion,
        vendor: JvmVendorSpec,
        implementation: JvmImplementation,
        nativeImageCapable: Boolean,
        operatingSystem: OperatingSystem,
        architecture: Architecture
    ): Package? {
        val distributions = match(vendor, implementation, version, nativeImageCapable)
        return distributions.asSequence().mapNotNull { distribution ->
            match(distribution.api_parameter, version, operatingSystem, architecture)
        }.firstOrNull()
    }

    internal fun match(vendor: JvmVendorSpec, implementation: JvmImplementation, version: JavaLanguageVersion, nativeImageCapable: Boolean): List<Distribution> {
        fetchDistributionsIfMissing()
        return match(distributions, vendor, implementation, version, nativeImageCapable)
    }

    private fun fetchDistributionsIfMissing() {
        if (distributions.isEmpty()) {
            val con = createConnection(
                DISTRIBUTIONS_PATH,
                mapOf("include_versions" to "true", "include_synonyms" to "true")
            )
            val json = readResponse(con)
            con.disconnect()

            distributions.addAll(parseDistributions(json))
        }
    }

    internal fun match(distributionName: String, version: JavaLanguageVersion, operatingSystem: OperatingSystem, architecture: Architecture): Package? {
        val versionApiKey = when {
            distributionName.startsWith("graalvm_community") -> "version"
            distributionName == "graalvm" -> "version"
            else -> "jdk_version"
        }

        val con = createConnection(
            PACKAGES_PATH,
            mapOf(
                versionApiKey to "$version",
                "distro" to distributionName,
                "operating_system" to operatingSystem.toApiValue(),
                "latest" to "available",
                "directly_downloadable" to "true"
            )
        )
        val json = readResponse(con)
        con.disconnect()

        val packages = parsePackages(json)
        return match(packages, architecture)
    }

    private fun createConnection(path: String, parameters: Map<String, String>): HttpURLConnection {
        val url = URL("$baseUrl/$path?${toParameterString(parameters)}")
        val con = url.openConnection() as HttpURLConnection
        con.setRequestProperty("Content-Type", "application/json")
        con.requestMethod = "GET"
        con.connectTimeout = CONNECT_TIMEOUT
        con.readTimeout = READ_TIMEOUT
        return con
    }

    private fun toParameterString(params: Map<String, String>): String {
        return params.entries.joinToString("&") {
            "${URLEncoder.encode(it.key, UTF_8.name())}=${URLEncoder.encode(it.value, UTF_8.name())}"
        }
    }

    private fun readResponse(con: HttpURLConnection): String {
        val status = con.responseCode
        if (status != HttpURLConnection.HTTP_OK) {
            throw GradleException("Requesting vendor list failed: ${readContent(con.errorStream)}")
        }
        return readContent(con.inputStream)
    }

    private fun readContent(stream: InputStream) = stream.bufferedReader().use(BufferedReader::readText)
}

/**
 * Resolves the default foojay Disco API base URL.
 *
 * Resolution order:
 *   1. The JVM system property [FOOJAY_API_BASE_URL_PROPERTY], if set and non-blank.
 *   2. The environment variable `FOOJAY_API_BASE_URL`, if set and non-blank.
 *   3. [DEFAULT_API_BASE_URL].
 */
internal fun resolveDefaultBaseUrl(): String {
    val fromSystemProperty = System.getProperty(FOOJAY_API_BASE_URL_PROPERTY)?.takeIf { it.isNotBlank() }
    if (fromSystemProperty != null) return fromSystemProperty
    val fromEnv = System.getenv("FOOJAY_API_BASE_URL")?.takeIf { it.isNotBlank() }
    if (fromEnv != null) return fromEnv
    return DEFAULT_API_BASE_URL
}
