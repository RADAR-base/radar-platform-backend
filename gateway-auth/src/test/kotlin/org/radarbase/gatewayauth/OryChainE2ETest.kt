@file:Suppress("ktlint") // dense e2e script style

package org.radarbase.gatewayauth

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import jakarta.ws.rs.DELETE
import jakarta.ws.rs.GET
import jakarta.ws.rs.PATCH
import jakarta.ws.rs.POST
import jakarta.ws.rs.PUT
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.container.ContainerRequestContext
import jakarta.ws.rs.core.Context
import jakarta.ws.rs.core.HttpHeaders
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.glassfish.grizzly.http.server.HttpServer
import org.glassfish.jersey.grizzly2.httpserver.GrizzlyHttpServerFactory
import org.glassfish.jersey.server.ResourceConfig
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.TestMethodOrder
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import java.io.File
import java.math.BigInteger
import java.net.CookieManager
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.KeyFactory
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.RSAPrivateKeySpec
import java.security.spec.RSAPublicKeySpec
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.Date

/**
 * Real Ory chain: Hydra (tokens) -> Oathkeeper (jwt authenticator + id_token mutator) -> this Jersey app
 * using GatewayAuthFilter + KetoChecker, with a real Keto holding the generated radar OPL.
 * Start the stack with gateway-auth/e2e/run.sh (sets ORY_E2E=1 and KEYS_DIR).
 */
@EnabledIfEnvironmentVariable(named = "ORY_E2E", matches = "1")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
class OryChainE2ETest {
    @Path("/")
    class App {
        @GET
        @Path("whoami")
        fun whoami(
            @Context r: ContainerRequestContext,
        ): String = (r.getProperty(GatewayAuthFilter.IDENTITY_PROPERTY) as GatewayIdentity).let { "${it.ketoSubjectId} ${it.isService}" }

        @GET
        @Path("kid")
        fun kid(
            @Context h: HttpHeaders,
        ): String = JWT.decode(h.getHeaderString("Authorization").removePrefix("Bearer ").trim()).keyId

        @GET
        @Path("projects/{name}/data")
        fun read(
            @PathParam("name") name: String,
            @Context r: ContainerRequestContext,
        ): String = check(name, Permits.PROJECT_READ, r)

        @PUT
        @Path("projects/{name}/data")
        fun write(
            @PathParam("name") name: String,
            @Context r: ContainerRequestContext,
        ): String = check(name, Permits.PROJECT_UPDATE, r)

        private fun check(
            name: String,
            permit: String,
            r: ContainerRequestContext,
        ): String {
            val id = r.getProperty(GatewayAuthFilter.IDENTITY_PROPERTY) as GatewayIdentity
            runBlocking { keto.require(Namespaces.PROJECT, name, permit, id) }
            return "ok"
        }

        @GET
        @Path("projects/{name}/status")
        fun sGet(): String = "public-GET"

        @POST
        @Path("projects/{name}/status")
        fun sPost(): String = "public-POST"

        @PUT
        @Path("projects/{name}/status")
        fun sPut(): String = "public-PUT"

        @PATCH
        @Path("projects/{name}/status")
        fun sPatch(): String = "public-PATCH"

        @DELETE
        @Path("projects/{name}/status")
        fun sDelete(): String = "public-DELETE"
    }

    private val proxy = "http://127.0.0.1:47111"
    private val oathApi = "http://127.0.0.1:47112"
    private val hydraPub = "http://127.0.0.1:47113"
    private val hydraAdmin = "http://127.0.0.1:47114"
    private val ketoRead = "http://127.0.0.1:47115"
    private val ketoWrite = "http://127.0.0.1:47116"
    private val app = "http://127.0.0.1:47110"
    private val issuer = "http://oathkeeper.test/"
    private val audience = "platform-test"
    private val projA = "O'Brien study @x"
    private val projB = "other"
    private val keysDir = File(System.getenv("KEYS_DIR"))
    private val composeDir = File("e2e")
    private val http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).connectTimeout(Duration.ofSeconds(5)).build()
    private lateinit var server: HttpServer
    private lateinit var svcToken: String
    private lateinit var alice: String
    private lateinit var aliceNoName: String
    private lateinit var bob: String
    private var signing = loadKey()

    class Key(val kid: String, val pub: RSAPublicKey, val priv: RSAPrivateKey)

    data class Resp(val status: Int, val body: String, val ms: Long)

    private fun loadKey(): Key {
        val k = Json.parseToJsonElement(File(keysDir, "mutator.jwks.json").readText()).jsonObject["keys"]!!.jsonArray[0].jsonObject
        val b = { n: String -> BigInteger(1, Base64.getUrlDecoder().decode(k[n]!!.jsonPrimitive.content)) }
        val kf = KeyFactory.getInstance("RSA")
        return Key(
            k["kid"]!!.jsonPrimitive.content,
            kf.generatePublic(RSAPublicKeySpec(b("n"), b("e"))) as RSAPublicKey,
            kf.generatePrivate(RSAPrivateKeySpec(b("n"), b("d"))) as RSAPrivateKey,
        )
    }

    private fun call(
        method: String,
        url: String,
        headers: Map<String, String> = emptyMap(),
        body: String? = null,
        client: HttpClient = http,
        timeout: Long = 15,
    ): Resp {
        val b = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(timeout))
        headers.forEach { (k, v) -> b.header(k, v) }
        b.method(method, if (body == null) HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofString(body))
        val t = System.nanoTime()
        val r = client.send(b.build(), HttpResponse.BodyHandlers.ofString())
        return Resp(r.statusCode(), r.body(), (System.nanoTime() - t) / 1_000_000).also {
            lastLocation = r.headers().firstValue("location").orElse("")
        }
    }

    private var lastLocation = ""

    private fun bearer(t: String) = mapOf("Authorization" to "Bearer $t")

    private fun json(s: String) = Json.parseToJsonElement(s).jsonObject

    private fun enc(s: String) = URLEncoder.encode(s, Charsets.UTF_8).replace("+", "%20")

    @BeforeAll
    fun setUp() {
        waitFor("hydra") { call("GET", "$hydraAdmin/health/ready").status == 200 }
        waitFor("keto") { call("GET", "$ketoRead/health/ready").status == 200 }
        call("DELETE", "$hydraAdmin/admin/clients/svc-client")
        call("DELETE", "$hydraAdmin/admin/clients/app-client")
        val ok = mapOf("Content-Type" to "application/json")
        assertEquals(
            201,
            call(
                "POST",
                "$hydraAdmin/admin/clients",
                ok,
                """{"client_id":"svc-client","client_secret":"s3cret-s3cret","grant_types":["client_credentials"],
                    "audience":["platform-backend"],"scope":"read","token_endpoint_auth_method":"client_secret_post"}""",
            ).status,
        )
        assertEquals(
            201,
            call(
                "POST",
                "$hydraAdmin/admin/clients",
                ok,
                """{"client_id":"app-client","client_secret":"s3cret-s3cret","grant_types":["authorization_code"],
                    "response_types":["code"],"redirect_uris":["http://localhost:9/cb"],"audience":["platform-backend"],
                    "scope":"openid","token_endpoint_auth_method":"client_secret_post"}""",
            ).status,
        )
        seedKeto()
        val verifier = IdTokenVerifier("$oathApi/.well-known/jwks.json", issuer, audience)
        keto = KetoChecker(ketoRead)
        server =
            GrizzlyHttpServerFactory.createHttpServer(
                URI("http://0.0.0.0:47110/"),
                ResourceConfig(App::class.java).register(GatewayAuthFilter(verifier, setOf("GET /projects/{name}/status"))),
            )
        svcToken = clientToken()
        alice = userToken("alice")
        aliceNoName = userToken(null, "kratos-id-777")
        bob = userToken("bob")
        waitFor("oathkeeper rules") { call("GET", "$proxy/whoami", bearer(svcToken)).status == 200 }
    }

    @AfterAll
    fun tearDown() = server.shutdownNow()

    private fun waitFor(
        what: String,
        seconds: Int = 60,
        f: () -> Boolean,
    ) {
        val end = System.currentTimeMillis() + seconds * 1000
        while (System.currentTimeMillis() < end) {
            if (runCatching(f).getOrDefault(false)) return
            Thread.sleep(500)
        }
        error("timeout waiting for $what")
    }

    private fun seedKeto() {
        waitFor("keto write") { call("GET", "$ketoWrite/health/ready").status == 200 }
        for ((o, s) in listOf(projA to "alice", projB to "bob")) {
            val body = """{"namespace":"Project","object":"$o","relation":"admins","subject_id":"$s"}"""
            assertEquals(201, call("PUT", "$ketoWrite/admin/relation-tuples", mapOf("Content-Type" to "application/json"), body).status)
        }
    }

    private fun clientToken(): String {
        val r =
            call(
                "POST",
                "$hydraPub/oauth2/token",
                mapOf("Content-Type" to "application/x-www-form-urlencoded"),
                "grant_type=client_credentials&client_id=svc-client&client_secret=s3cret-s3cret&audience=platform-backend&scope=read",
            )
        assertEquals(200, r.status, r.body)
        return json(r.body)["access_token"]!!.jsonPrimitive.content
    }

    /** Authorization-code round trip against Hydra; the login/consent app is played by admin API calls. */
    private fun userToken(
        userName: String?,
        subject: String = userName!!,
    ): String {
        val c = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).cookieHandler(CookieManager()).build()
        val q = "client_id=app-client&response_type=code&scope=openid&state=state-12345678&audience=platform-backend&redirect_uri=" + enc("http://localhost:9/cb")
        val fix = { u: String -> u.replace("http://hydra:4444", hydraPub) }
        call("GET", "$hydraPub/oauth2/auth?$q", client = c)
        val loginChallenge = lastLocation.substringAfter("login_challenge=").substringBefore("&")
        val json = mapOf("Content-Type" to "application/json")
        var r = call("PUT", "$hydraAdmin/admin/oauth2/auth/requests/login/accept?login_challenge=$loginChallenge", json, """{"subject":"$subject"}""", c)
        call("GET", fix(json(r.body)["redirect_to"]!!.jsonPrimitive.content), client = c)
        val consentChallenge = lastLocation.substringAfter("consent_challenge=").substringBefore("&")
        val session = if (userName != null) """{"access_token":{"user_name":"$userName"}}""" else "{}"
        r =
            call(
                "PUT", "$hydraAdmin/admin/oauth2/auth/requests/consent/accept?consent_challenge=$consentChallenge", json,
                """{"grant_scope":["openid"],"grant_access_token_audience":["platform-backend"],"session":$session}""", c,
            )
        call("GET", fix(json(r.body)["redirect_to"]!!.jsonPrimitive.content), client = c)
        val code = lastLocation.substringAfter("code=").substringBefore("&")
        r =
            call(
                "POST", "$hydraPub/oauth2/token", mapOf("Content-Type" to "application/x-www-form-urlencoded"),
                "grant_type=authorization_code&code=$code&client_id=app-client&client_secret=s3cret-s3cret&redirect_uri=" + enc("http://localhost:9/cb"),
            )
        assertEquals(200, r.status, r.body)
        return json(r.body)["access_token"]!!.jsonPrimitive.content
    }

    private fun forge(
        key: Key = signing,
        iss: String = issuer,
        aud: String = audience,
        sub: String = "mallory",
        exp: Instant = Instant.now().plusSeconds(60),
        extra: Map<String, String> = mapOf("user_name" to "alice"),
    ): String =
        JWT.create().withKeyId(key.kid).withIssuer(iss).withAudience(aud).withSubject(sub)
            .withIssuedAt(Date.from(Instant.now().minusSeconds(5))).withExpiresAt(Date.from(exp))
            .also { b -> extra.forEach { (k, v) -> b.withClaim(k, v) } }
            .sign(Algorithm.RSA256(key.pub, key.priv))

    private fun b64(s: String) = Base64.getUrlEncoder().withoutPadding().encodeToString(s.toByteArray())

    // ---------- 1. identities through the real chain ----------

    @Test
    @Order(1)
    fun s1_client_credentials_through_oathkeeper_is_service() {
        val r = call("GET", "$proxy/whoami", bearer(svcToken))
        assertEquals(200, r.status, r.body)
        assertEquals("client:svc-client true", r.body)
    }

    @Test
    @Order(2)
    fun s1_user_token_with_user_name_uses_user_name() {
        val r = call("GET", "$proxy/whoami", bearer(alice))
        assertEquals(200, r.status, r.body)
        assertEquals("alice false", r.body)
    }

    @Test
    @Order(3)
    fun s1_user_token_without_user_name_falls_back_to_sub() {
        val r = call("GET", "$proxy/whoami", bearer(aliceNoName))
        assertEquals(200, r.status, r.body)
        assertEquals("kratos-id-777 false", r.body)
    }

    @Test
    @Order(4)
    fun s1_naive_claims_template_does_not_make_user_without_user_name_a_service() {
        // A rule that forwards client_id for every token (user tokens carry it too) must not create a service:
        // isService needs client_id == sub (ruling R22).
        val r = call("GET", "$proxy/naive/whoami", bearer(aliceNoName))
        assertEquals(200, r.status, r.body)
        assertEquals("kratos-id-777 false", r.body)
    }

    // ---------- 2. bypass and forged id_tokens ----------

    @Test
    @Order(10)
    fun s2_raw_hydra_token_direct_is_401() {
        for (t in listOf(svcToken, alice)) assertEquals(401, call("GET", "$app/whoami", bearer(t)).status)
    }

    @Test
    @Order(11)
    fun s2_no_or_bad_header_direct_and_via_chain_is_401() {
        assertEquals(401, call("GET", "$app/whoami").status)
        assertEquals(401, call("GET", "$proxy/whoami").status)
        assertEquals(401, call("GET", "$proxy/whoami", bearer("garbage")).status)
        assertEquals(401, call("GET", "$app/whoami", mapOf("Authorization" to "Basic YWxpY2U6eA==")).status)
    }

    @Test
    @Order(12)
    fun s2_control_properly_signed_id_token_direct_is_200() {
        val r = call("GET", "$app/whoami", bearer(forge()))
        assertEquals(200, r.status, r.body)
        assertEquals("alice false", r.body)
    }

    @Test
    @Order(13)
    fun s2_forged_id_tokens_are_401() {
        val other = java.security.KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val otherKey = Key(signing.kid, other.public as RSAPublicKey, other.private as RSAPrivateKey)
        val otherKidKey = Key("not-a-known-kid", other.public as RSAPublicKey, other.private as RSAPrivateKey)
        val payload = """{"iss":"$issuer","aud":"$audience","sub":"x","user_name":"alice","exp":${Instant.now().epochSecond + 60}}"""
        val hmacKeys =
            listOf(
                signing.pub.encoded,
                ("-----BEGIN PUBLIC KEY-----\n" + Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(signing.pub.encoded) + "\n-----END PUBLIC KEY-----\n").toByteArray(),
            )
        val forged =
            mapOf(
                "other key, same kid" to forge(key = otherKey),
                "other key, other kid" to forge(key = otherKidKey),
                "wrong iss" to forge(iss = "http://evil/"),
                "wrong aud" to forge(aud = "account-service"),
                "expired" to forge(exp = Instant.now().minusSeconds(3600)),
                "alg none" to "${b64("""{"alg":"none","typ":"JWT","kid":"${signing.kid}"}""")}.${b64(payload)}.",
                "alg none, empty sig absent" to "${b64("""{"alg":"none","typ":"JWT"}""")}.${b64(payload)}",
                "payload tampered" to forge().split('.').let { "${it[0]}.${b64(payload)}.${it[2]}" },
            ) +
                hmacKeys.mapIndexed {
                        i,
                        k,
                    ->
                    "HS256 with public key #$i" to JWT.create().withKeyId(signing.kid).withIssuer(issuer).withAudience(audience).withSubject("x").withExpiresAt(Date.from(Instant.now().plusSeconds(60))).sign(Algorithm.HMAC256(k))
                }
        for ((name, t) in forged) assertEquals(401, call("GET", "$app/whoami", bearer(t)).status, name)
    }

    // ---------- 3. Keto allow / deny with real tuples ----------

    private fun data(
        method: String,
        project: String,
        token: String,
    ) = call(method, "$proxy/projects/${enc(project)}/data", bearer(token))

    @Test
    @Order(20)
    fun s3_project_admin_allowed_other_denied() {
        assertEquals(200, data("GET", projA, alice).status)
        assertEquals(200, data("PUT", projA, alice).status)
        assertEquals(403, data("GET", projA, bob).status)
        assertEquals(403, data("PUT", projA, bob).status)
        assertEquals(403, data("GET", projB, alice).status)
        assertEquals(200, data("GET", projB, bob).status)
        assertEquals(403, data("GET", projA, svcToken).status)
        assertEquals(403, data("GET", projA, aliceNoName).status)
        assertEquals(403, data("GET", "does-not-exist", alice).status)
    }

    // ---------- 6. public path pattern ----------

    @Test
    @Order(30)
    fun s6_public_pattern_is_public_for_its_method_only() {
        val seen =
            listOf(
                "GET",
                "POST",
                "PUT",
                "PATCH",
                "DELETE",
                "HEAD",
                "OPTIONS",
            ).associateWith { call(it, "$app/projects/x/status").status }
        println("S6 methods direct: $seen")
        assertEquals(200, seen["GET"], "$seen")
        assertEquals(setOf(401), seen.filterKeys { it != "GET" }.values.toSet(), "$seen")
        // Through Oathkeeper only GET has a rule: other methods never reach the service.
        val chain = listOf("GET", "POST", "PUT", "DELETE").associateWith { call(it, "$proxy/projects/x/status").status }
        println("S6 methods via chain: $chain")
        assertEquals(200, chain["GET"])
        assertEquals(setOf(404), chain.filterKeys { it != "GET" }.values.toSet())
    }

    @Test
    @Order(31)
    fun s6_path_variants_direct() {
        val variants =
            listOf(
                "/projects/x/status/", "/projects//status", "/projects/x/y/status", "/Projects/x/status", "/projects/x/status;a=b",
                "/projects/x/status/../../whoami", "/projects/x/status/%2e%2e/%2e%2e/whoami", "/projects/%2e%2e/whoami/status",
                "/projects/a%2Fb/status", "/projects/x%2fstatus", "/projects/x%5Cstatus", "//projects/x/status", "/projects/x/status?x=/whoami", "/projects/x/status/%2e%2e/data",
            )
        val seen = variants.associateWith { call("GET", app + it).status }
        println("S6 variants direct: $seen")
        // Whatever the variant, whoami/data must never be reached unauthenticated.
        val leaked =
            seen.filter {
                    (k, v) ->
                v == 200 && k != "/projects/x/status/" && k != "//projects/x/status" && !k.endsWith("?x=/whoami")
            }
        assertTrue(leaked.isEmpty(), "unauthenticated 200 for $leaked")
        // Encoded separators are refused outright (ruling R23).
        assertEquals(setOf(400), seen.filterKeys { it.contains("%2f", true) || it.contains("%5c", true) }.values.toSet(), "$seen")
    }

    // ---------- 4. Keto stopped and hung ----------

    private fun compose(vararg args: String) {
        val p = ProcessBuilder(listOf("docker", "compose") + args).directory(composeDir).redirectErrorStream(true)
        p.environment()["KEYS_DIR"] = keysDir.absolutePath
        val proc = p.start()
        val out = proc.inputStream.bufferedReader().readText()
        assertEquals(0, proc.waitFor(), out)
    }

    @Test
    @Order(40)
    fun s4_keto_paused_is_503_bounded_never_200() {
        compose("pause", "keto")
        try {
            val times = (1..3).map { data("GET", projA, alice) }
            println("S4 paused: ${times.map { it.status to it.ms }}")
            assertTrue(times.all { it.status == 503 }, "$times")
            assertTrue(times.all { it.ms < 4000 }, "$times")
        } finally {
            compose("unpause", "keto")
        }
        waitFor("keto back") { data("GET", projA, alice).status == 200 }
    }

    @Test
    @Order(41)
    fun s4_keto_stopped_is_503_never_200() {
        compose("stop", "keto")
        try {
            val times = (1..3).map { data("GET", projA, alice) }
            println("S4 stopped: ${times.map { it.status to it.ms }}")
            assertTrue(times.all { it.status == 503 }, "$times")
            assertTrue(times.all { it.ms < 4000 }, "$times")
        } finally {
            compose("start", "keto")
            waitFor("keto up") { call("GET", "$ketoRead/health/ready").status == 200 }
            seedKeto() // memory DSN: tuples are gone after a restart
        }
        assertEquals(200, data("GET", projA, alice).status)
    }

    // ---------- 5. Oathkeeper key rotation ----------

    @Test
    @Order(50)
    fun s5_rotated_oathkeeper_key_is_picked_up_without_service_restart() {
        val oldKid = call("GET", "$proxy/kid", bearer(alice)).body
        assertEquals(signing.kid, oldKid)
        val oldKey = signing
        val gen = ProcessBuilder("docker", "run", "--rm", "oryd/oathkeeper:v26.2.0", "credentials", "generate", "--alg", "RS256").start()
        val jwks = gen.inputStream.bufferedReader().readText()
        assertEquals(0, gen.waitFor())
        File(keysDir, "mutator.jwks.json").writeText(jwks)
        val t0 = System.currentTimeMillis()
        var autoReload = false
        runCatching {
            waitFor("oathkeeper reloads file", 20) { call("GET", "$proxy/kid", bearer(alice)).body != oldKid }
            autoReload = true
        }
        println("S5 oathkeeper reloaded rotated file by itself: $autoReload (${System.currentTimeMillis() - t0} ms)")
        if (!autoReload) compose("restart", "oathkeeper")
        val t1 = System.currentTimeMillis()
        waitFor("new kid served", 60) { call("GET", "$proxy/kid", bearer(alice)).let { it.status == 200 && it.body != oldKid } }
        val newKid = call("GET", "$proxy/kid", bearer(alice)).body
        // First authenticated request after rotation: service must fetch the unknown kid itself.
        val r = call("GET", "$proxy/whoami", bearer(alice))
        println(
            "S5 first whoami after rotation: ${r.status} ${r.body} (${r.ms} ms); new kid != old: ${newKid != oldKid}; service-visible switch ${System.currentTimeMillis() - t1} ms after Oathkeeper ready",
        )
        assertEquals(200, r.status, r.body)
        assertNotEquals(oldKid, newKid)
        // Retired key: JWKS cache (1 h) still trusts it, i.e. a token signed with the retired key is accepted until the cache expires.
        val retired = call("GET", "$app/whoami", bearer(forge(key = oldKey))).status
        println("S5 token signed with retired key accepted by service: $retired")
        signing = loadKey()
    }
}

internal lateinit var keto: KetoChecker
