package jp.nuits.echomuse.protocol

import jp.nuits.echomuse.ble.dispatchDelayedBleCompletion
import jp.nuits.echomuse.service.EchoMuseRuntime
import jp.nuits.echomuse.service.ErrorSeverity
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import okhttp3.*
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class RequestGatesTest {
    @Test
    fun postRedirectsPreserveOriginAndStripProxyCredentials() {
        val start = Request.Builder().url("https://example.org/start").post("{}".toRequestBody())
            .header("Proxy-Authorization", "proxy").header("Authorization", "device").build()
        fun follow(code: Int, location: String): List<Request> {
            val requests = mutableListOf<Request>()
            val client = OkHttpClient.Builder().addInterceptor {
                requests.add(it.request())
                Response.Builder().request(it.request()).protocol(Protocol.HTTP_1_1).code(code)
                    .message("redirect").header("Location", location).body("".toResponseBody()).build()
            }.build()
            MuseApi.executeWithinOrigin(start, client).close()
            return requests
        }
        for (code in listOf(307, 308)) {
            val requests = follow(code, "/next")
            assertEquals(6, requests.size)
            for (req in requests.drop(1)) {
                assertEquals("POST", req.method)
                assertSame(start.body, req.body)
                assertNull(req.header("Proxy-Authorization"))
                assertEquals("device", req.header("Authorization"))
            }
            for (url in listOf("https://other.example/", "http://example.org/", "https://example.org:444/")) {
                assertEquals(1, follow(code, url).size)
            }
        }
        for (code in 301..303) assertEquals(1, follow(code, "/next").size)
    }

    @Test
    fun wakeHasGlobalFloorAndSeparateVmHolds() = runBlocking {
        var time = 0L
        val gate = WakeGate({ time }, { 0.0 })
        gate.request("owner", "a") { WakeVmAnswer(429) }
        time = 29_999
        gate.request("owner", "b") { error("global floor") }
        time++
        gate.request("owner", "b") { WakeVmAnswer(403) }
        time = 60_000
        gate.request("owner", "a") { WakeVmAnswer(503) }
        time = 179_999
        gate.request("owner", "a") { error("exponential delay") }
        time++
        var sent = 0
        gate.request("owner", "a") { sent++; WakeVmAnswer(503, 7200.0) }
        time = 629_999
        gate.request("owner", "b") { error("refusal") }
        time++
        gate.request("owner", "b") { sent++; WakeVmAnswer(200) }
        time = 3_779_999
        gate.request("owner", "a") { error("retry-after") }
        time++
        gate.request("owner", "a") { sent++; WakeVmAnswer(200) }
        assertEquals(3, sent)
    }

    @Test
    fun newOwnerResetsBothWakeLimits() = runBlocking {
        val gate = WakeGate({ 0L }, { 0.0 })
        gate.request("first", "vm") { WakeVmAnswer(401) }
        gate.request("first", "vm") { error("old owner should be held") }
        var sent = false
        gate.request("second", "vm") { sent = true; WakeVmAnswer(200) }
        assertTrue(sent)
    }

    @Test
    fun wakeLoadsRotatedTokenUnderLockAndPreservesLimitsOnAbortedSend() = runBlocking {
        val dir = java.nio.file.Files.createTempDirectory("wake-lock-test").toFile()
        try {
            val store = GadgetStateStore(dir)
            val initial = SavedPairing("old-access", "r1", "device", "", "", "", "", 0, "", "gadget-112233", pairingId = "owner-1")
            store.saveNewPairing(initial)
            val owner1 = store.loadPairing()!!.ownerKey()

            var time = 0L
            val gate = WakeGate({ time }, { 0.0 })
            val firstEntered = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            val observedTokens = java.util.Collections.synchronizedList(mutableListOf<String>())

            val firstJob = launch(Dispatchers.Default) {
                gate.request(owner1, "vm-a") {
                    val tok = store.loadPairing()?.takeIf { it.ownerKey() == owner1 }?.accessToken ?: return@request null
                    observedTokens.add(tok)
                    firstEntered.complete(Unit)
                    runBlocking { releaseFirst.await() }
                    time = 30_000L
                    WakeVmAnswer(200)
                }
            }
            var secondJob: Job? = null
            try {
                withTimeout(5_000L) { firstEntered.await() }

                secondJob = launch(Dispatchers.Default) {
                    gate.request(owner1, "vm-b") {
                        val tok = store.loadPairing()?.takeIf { it.ownerKey() == owner1 }?.accessToken ?: return@request null
                        observedTokens.add(tok)
                        WakeVmAnswer(200)
                    }
                }
                // Give secondJob time to park on WakeGate's mutex before rotation finishes.
                delay(40L)
                assertTrue(store.rotate(initial) { TokenRefreshAnswer("new-access", "r2", 200) }.first)
            } finally {
                releaseFirst.complete(Unit)
                withTimeout(5_000L) {
                    firstJob.join()
                    secondJob?.join()
                }
            }
            assertEquals(listOf("old-access", "new-access"), observedTokens.toList())

            // Aborted send (null) neither burns the 30s floor nor resets a newer owner's hold.
            time = 60_000L
            gate.request("owner-2", "vm-c") { WakeVmAnswer(401) }
            val replacement = initial.copy(accessToken = "owner2-access", refreshToken = "s1", pairingId = "owner-2")
            store.saveNewPairing(replacement)
            // Stale owner-1 coroutine wakes up after owner-2 paired and returns null inside send.
            gate.request(owner1, "vm-a") {
                store.loadPairing()?.takeIf { it.ownerKey() == owner1 } ?: return@request null
                WakeVmAnswer(200)
            }
            // owner-2's 401 hold on vm-c and 30s floor must still be enforced.
            gate.request("owner-2", "vm-c") { error("stale owner aborted send must not clear owner-2 hold") }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun refreshDistinguishesDnsFailureFromLostResponse() = runBlocking {
        val gate = RotationGate { 0L }
        val offline = OkHttpClient.Builder().dns(object : Dns {
            override fun lookup(hostname: String): List<java.net.InetAddress> =
                throw java.net.UnknownHostException(hostname)
        }).proxy(java.net.Proxy.NO_PROXY).build()
        val failure = MuseApi.refreshDeviceToken("test", "test", "https://offline.invalid", client = offline)
        assertNull(failure.status)
        gate.run("test") { false to failure.status }
        java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5000
            val reader = async(Dispatchers.IO) {
                server.accept().use { socket ->
                    socket.soTimeout = 5000
                    assertTrue(socket.getInputStream().bufferedReader().readLine().startsWith("POST "))
                }
            }
            val local = OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY).build()
            val lost = MuseApi.refreshDeviceToken("test", "test", "http://127.0.0.1:${server.localPort}", client = local)
            reader.await()
            assertEquals(MuseApi.NO_ANSWER, lost.status)
            var retried = false
            gate.run("test") { retried = true; false to lost.status }
            assertTrue(retried)
            gate.run("test") { error("request already sent") }
        }
        Unit
    }

    @Test
    fun rotationJournalTracksOnlyUncertainAttemptsAndRefusalStopsRetries() {
        val dir = java.nio.file.Files.createTempDirectory("rotation-test").toFile()
        try {
            val store = GadgetStateStore(dir)
            val journal = dir.resolve(".rotation.json")
            val first = SavedPairing("a", "r", "device", "", "", "", "", 0, "", "gadget-112233", pairingId = "one")
            store.saveNewPairing(first)
            fun attempt(code: Int?) = store.rotate(first) {
                assertTrue(journal.exists())
                TokenRefreshAnswer(null, null, code)
            }
            for (status in listOf(null, 503, 429)) {
                assertEquals(false to status, attempt(status))
                assertFalse(journal.exists())
            }
            attempt(MuseApi.NO_ANSWER)
            assertTrue(journal.exists())
            attempt(503)
            assertTrue(journal.exists())
            assertEquals(false to 401, attempt(401))
            assertFalse(journal.exists())
            assertNull(store.loadPairing())
            store.rotate(first) { error("refused token reused") }

            val second = first.copy(pairingId = "two")
            for (answer in listOf(TokenRefreshAnswer(null, null, 401), TokenRefreshAnswer("old", "stale", 200))) {
                store.saveNewPairing(first)
                store.rotate(first) {
                    store.saveNewPairing(second)
                    answer
                }
                assertEquals(second, store.loadPairing())
            }
            assertTrue(store.rotate(second) { TokenRefreshAnswer("new", "next", 200) }.first)
            assertFalse(journal.exists())
            assertTrue(store.rotate(second) { error("already rotated") }.first)
            assertEquals("next", store.loadPairing()?.refreshToken)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun concurrentUncertainRefreshIsHeldForFiveMinutes() = runBlocking {
        for (status in listOf(0, 500, 502, 504)) {
            var time = 0L
            val gate = RotationGate { time }
            val calls = java.util.concurrent.atomic.AtomicInteger()
            coroutineScope {
                repeat(8) {
                    launch(Dispatchers.Default) {
                        gate.run("one") { calls.incrementAndGet(); false to status }
                    }
                }
            }
            assertEquals(1, calls.get())
            time = 299_999
            gate.run("one") { error("premature retry") }
            time++
            assertEquals(503, gate.run("one") { false to 503 }.second)
            assertTrue(gate.run("one") { true to 200 }.first)
        }
    }

    @Test
    fun staleTokenRotationSuccessDoesNotClearHeldNewerToken() = runBlocking {
        val dir = java.nio.file.Files.createTempDirectory("rotation-stale-hold-test").toFile()
        try {
            val store = GadgetStateStore(dir)
            val pairingA = SavedPairing("a1", "A", "device", "", "", "", "", 0, "", "gadget-112233", pairingId = "one")
            store.saveNewPairing(pairingA)
            assertTrue(store.rotate(pairingA) { TokenRefreshAnswer("a2", "B", 200) }.first)
            val pairingB = store.loadPairing()!!
            assertEquals("B", pairingB.refreshToken)

            var time = 1_000L
            val gate = RotationGate { time }
            var bSends = 0

            // 1. B loses its response -> held for 300s.
            assertEquals(
                false to MuseApi.NO_ANSWER,
                gate.run(pairingB.refreshToken) {
                    store.rotate(pairingB) {
                        bSends++
                        TokenRefreshAnswer(null, null, MuseApi.NO_ANSWER)
                    }
                },
            )
            assertEquals(1, bSends)

            // 2. Immediate retry of B is blocked.
            assertEquals(
                false to MuseApi.NO_ANSWER,
                gate.run(pairingB.refreshToken) { error("B should still be held") },
            )
            assertEquals(1, bSends)

            // 3. Stale A completes as already rotated (true to 200) -> must NOT clear B's hold.
            assertEquals(
                true to 200,
                gate.run(pairingA.refreshToken) {
                    store.rotate(pairingA) { error("A is already rotated") }
                },
            )

            // 4. B must still be held within the 300s window.
            assertEquals(
                false to MuseApi.NO_ANSWER,
                gate.run(pairingB.refreshToken) {
                    bSends++
                    false to MuseApi.NO_ANSWER
                },
            )
            assertEquals(1, bSends)

            // 5. After 300s, B is allowed again.
            time += 300_000L
            assertEquals(
                true to 200,
                gate.run(pairingB.refreshToken) {
                    store.rotate(pairingB) {
                        bSends++
                        TokenRefreshAnswer("a3", "C", 200)
                    }
                },
            )
            assertEquals(2, bSends)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun authUnpairAndManualUnpairClearPinnedNotice() {
        EchoMuseRuntime.executeDeviceCommand("display.card", JSONObject().put("text", "previous owner card"))
        assertEquals("previous owner card", EchoMuseRuntime.state.value.pinnedNotice)

        EchoMuseRuntime.handleAuthUnpaired("refresh_rejected", "re-pair required")
        assertFalse(EchoMuseRuntime.state.value.isPaired)
        assertEquals(ErrorSeverity.AUTH_REQUIRED, EchoMuseRuntime.state.value.errorSeverity)
        assertEquals("", EchoMuseRuntime.state.value.pinnedNotice)
        assertEquals("", EchoMuseRuntime.state.value.transcriptText)
        assertEquals("Muse", EchoMuseRuntime.state.value.museName)

        EchoMuseRuntime.executeDeviceCommand("display.card", JSONObject().put("text", "second owner card"))
        assertEquals("second owner card", EchoMuseRuntime.state.value.pinnedNotice)
        EchoMuseRuntime.unpairDevice()
        assertEquals("", EchoMuseRuntime.state.value.pinnedNotice)
        assertEquals("", EchoMuseRuntime.state.value.transcriptText)
    }

    @Test
    fun webSocketUpgradeFollowsSameOriginAndBlocksCrossOrigin() = runBlocking {
        val desc = DeviceDescription("gadget-112233", "Test", "0.1.0", guide = "guide")
        suspend fun dial(handler: (Request) -> Response): Pair<LinkOutcome, List<Request>> {
            val seen = java.util.Collections.synchronizedList(mutableListOf<Request>())
            val client = OkHttpClient.Builder()
                .followRedirects(false)
                .followSslRedirects(false)
                .addInterceptor {
                    seen.add(it.request())
                    handler(it.request())
                }
                .build()
            val sess = LinkSession(
                noiseHost = "example.org",
                vmId = "vm-1",
                vmAuthToken = "vm-tok",
                device = desc,
                registerDevice = false,
                httpClient = client,
            )
            return sess.run(CompletableDeferred()) to seen
        }

        val (sameOutcome, sameReqs) = dial { req ->
            if (req.url.encodedPath == "/v1/noise") {
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(307)
                    .message("redirect").header("Location", "/v2/noise?vm_id=vm-1").body("".toResponseBody()).build()
            } else {
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(401)
                    .message("unauthorized").body("".toResponseBody()).build()
            }
        }
        assertEquals(LinkOutcome.AUTH_REJECTED, sameOutcome)
        assertEquals(2, sameReqs.size)
        assertEquals("/v2/noise", sameReqs[1].url.encodedPath)
        assertEquals("Bearer vm-tok", sameReqs[1].header("Authorization"))

        val (queryOutcome, queryReqs) = dial { req ->
            if (req.url.queryParameter("vm_id") == "vm-1") {
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(307)
                    .message("redirect").header("Location", "?vm_id=vm-2").body("".toResponseBody()).build()
            } else {
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(401)
                    .message("unauthorized").body("".toResponseBody()).build()
            }
        }
        assertEquals(LinkOutcome.AUTH_REJECTED, queryOutcome)
        assertEquals(2, queryReqs.size)
        assertEquals("/v1/noise", queryReqs[1].url.encodedPath)
        assertEquals("vm-2", queryReqs[1].url.queryParameter("vm_id"))

        for (bad in listOf(
            "wss://other.example/v1/noise",
            "ws://example.org/v1/noise",
            "https://example.org/v1/noise",
            "wss://example.org:444/v1/noise",
        )) {
            val (out, reqs) = dial { req ->
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(302)
                    .message("redirect").header("Location", bad).body("".toResponseBody()).build()
            }
            assertEquals(LinkOutcome.CLOSED, out)
            assertEquals(1, reqs.size)
        }

        val (loopOut, loopReqs) = dial { req ->
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(302)
                .message("redirect").header("Location", "/loop").body("".toResponseBody()).build()
        }
        assertEquals(LinkOutcome.CLOSED, loopOut)
        assertEquals(6, loopReqs.size)
    }

    @Test
    fun rotationDiskFailuresSkipUnjournaledSendAndHoldUnsavedAnswer() = runBlocking {
        val dir = java.nio.file.Files.createTempDirectory("rotation-io-test").toFile()
        try {
            val store = GadgetStateStore(dir)
            val journal = dir.resolve(".rotation.json")
            val first = SavedPairing("a", "r", "device", "", "", "", "", 0, "", "gadget-112233", pairingId = "one")
            store.saveNewPairing(first)

            // 1. Journal write failure: never send the single-use refresh token.
            var sent = false
            val unjournaled = store.rotate(first, writeFile = { _, _ -> throw java.io.IOException("disk full") }) {
                sent = true
                TokenRefreshAnswer("new", "next", 200)
            }
            assertFalse(sent)
            assertEquals(false to null, unjournaled)

            // 2. Post-send pairing save failure: preserve .rotation.json and return NO_ANSWER so RotationGate holds.
            var time = 0L
            val gate = RotationGate { time }
            val saveFailed = gate.run(first.refreshToken) {
                store.rotate(first, writeFile = { target, content ->
                    if (target.name == "pairing.json") throw java.io.IOException("disk full")
                    target.writeText(content, Charsets.UTF_8)
                }) {
                    TokenRefreshAnswer("new", "next", 200)
                }
            }
            assertEquals(false to MuseApi.NO_ANSWER, saveFailed)
            assertTrue(journal.exists())
            assertEquals("r", store.loadPairing()?.refreshToken)
            gate.run(first.refreshToken) { error("must hold for 5 minutes after save failure") }
            Unit
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun wakeVmDoesNotAutoRetry503RetryAfterZeroAndFollows307() {
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val bodies = java.util.Collections.synchronizedList(mutableListOf<String>())
        var redirectPhase = false
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { ex ->
            calls.incrementAndGet()
            bodies.add(ex.requestBody.readBytes().toString(Charsets.UTF_8))
            if (!redirectPhase) {
                ex.responseHeaders.add("Retry-After", "0")
                ex.sendResponseHeaders(503, 0)
                ex.responseBody.close()
            } else if (ex.requestURI.path == "/vm/wake") {
                ex.responseHeaders.add("Location", "/v2/vm/wake")
                ex.sendResponseHeaders(307, 0)
                ex.responseBody.close()
            } else {
                ex.sendResponseHeaders(200, 0)
                ex.responseBody.close()
            }
        }
        server.start()
        try {
            val client = OkHttpClient.Builder()
                .proxy(java.net.Proxy.NO_PROXY)
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
            val base = "http://127.0.0.1:${server.address.port}"

            val ans503 = MuseApi.wakeVm("tok", "vm-1", base, client)
            assertEquals(503, ans503.status)
            assertEquals(0.0, ans503.retryAfterSeconds!!, 0.001)
            assertEquals(1, calls.get())

            calls.set(0)
            bodies.clear()
            redirectPhase = true
            val ans200 = MuseApi.wakeVm("tok", "vm-1", base, client)
            assertEquals(200, ans200.status)
            assertEquals(2, calls.get())
            assertEquals(listOf("{\"vm_id\":\"vm-1\"}", "{\"vm_id\":\"vm-1\"}"), bodies.toList())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun unpairIfOwnerRemovesOnlyMatchingPairingAcrossRotation() {
        val dir = java.nio.file.Files.createTempDirectory("unpair-owner-test").toFile()
        try {
            val store = GadgetStateStore(dir)
            val first = SavedPairing("a1", "r1", "device", "", "", "", "", 0, "", "gadget-112233", pairingId = "one")
            store.saveNewPairing(first)
            val firstOwner = store.loadPairing()!!.ownerKey()
            assertTrue(store.rotate(first) { TokenRefreshAnswer("a2", "r2", 200) }.first)
            assertTrue(store.unpairIfOwner(firstOwner))
            assertNull(store.loadPairing())
            assertFalse(store.unpairIfOwner(firstOwner))

            store.saveNewPairing(first)
            val second = first.copy(accessToken = "b1", refreshToken = "s1", pairingId = "two")
            store.saveNewPairing(second)
            assertFalse(store.unpairIfOwner(firstOwner))
            assertEquals(second, store.loadPairing())
            assertTrue(store.unpairIfOwner(second.ownerKey()))
            assertNull(store.loadPairing())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun handshakeMsg2TimeoutReturnsClosedWithoutCancellingCallerLoop() = runBlocking {
        val desc = DeviceDescription("gadget-112233", "Test", "0.1.0", guide = "guide")
        val upgraded = Channel<Unit>(capacity = Channel.UNLIMITED)
        val sockets = java.util.Collections.synchronizedList(mutableListOf<java.net.Socket>())
        java.net.ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1")).use { server ->
            val acceptJob = launch(Dispatchers.IO) {
                while (isActive) {
                    val sock = try {
                        server.accept()
                    } catch (_: Exception) {
                        break
                    }
                    sockets.add(sock)
                    launch(Dispatchers.IO) {
                        try {
                            val reader = sock.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                            var wsKey = ""
                            while (true) {
                                val line = reader.readLine() ?: return@launch
                                if (line.isEmpty()) break
                                if (line.startsWith("Sec-WebSocket-Key:", ignoreCase = true)) {
                                    wsKey = line.substringAfter(':').trim()
                                }
                            }
                            val accept = java.util.Base64.getEncoder().encodeToString(
                                java.security.MessageDigest.getInstance("SHA-1")
                                    .digest((wsKey + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray(Charsets.US_ASCII))
                            )
                            val resp = "HTTP/1.1 101 Switching Protocols\r\n" +
                                "Upgrade: websocket\r\n" +
                                "Connection: Upgrade\r\n" +
                                "Sec-WebSocket-Accept: $accept\r\n\r\n"
                            sock.getOutputStream().write(resp.toByteArray(Charsets.US_ASCII))
                            sock.getOutputStream().flush()
                            upgraded.trySend(Unit)
                            // Hold socket open and drain msg1 without ever sending Noise msg2.
                            val buf = ByteArray(256)
                            while (sock.getInputStream().read(buf) >= 0) {
                                // stall handshake at msg2
                            }
                        } catch (_: Exception) {
                        }
                    }
                }
            }
            try {
                val client = OkHttpClient.Builder()
                    .proxy(java.net.Proxy.NO_PROXY)
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .build()
                val wsUrl = "ws://127.0.0.1:${server.localPort}/v1/noise?vm_id=vm-1"

                val outcomes = mutableListOf<LinkOutcome>()
                val loopJob = launch {
                    repeat(2) {
                        val sess = LinkSession(
                            noiseHost = "127.0.0.1",
                            vmId = "vm-1",
                            vmAuthToken = "vm-tok",
                            device = desc,
                            registerDevice = false,
                            httpClient = client,
                            handshakeTimeoutMs = 80L,
                            noiseUrlOverride = wsUrl,
                        )
                        outcomes.add(sess.run(CompletableDeferred()))
                    }
                }
                withTimeout(3_000L) { loopJob.join() }
                assertFalse(loopJob.isCancelled)
                assertEquals(listOf(LinkOutcome.CLOSED, LinkOutcome.CLOSED), outcomes)

                // External cancellation while stalled in msg2 handshake must still propagate.
                var caughtCancellation = false
                val cancelJob = launch {
                    try {
                        val sess = LinkSession(
                            noiseHost = "127.0.0.1",
                            vmId = "vm-1",
                            vmAuthToken = "vm-tok",
                            device = desc,
                            registerDevice = false,
                            httpClient = client,
                            handshakeTimeoutMs = 10_000L,
                            noiseUrlOverride = wsUrl,
                        )
                        sess.run(CompletableDeferred())
                    } catch (e: CancellationException) {
                        caughtCancellation = true
                        throw e
                    }
                }
                while (upgraded.tryReceive().isSuccess) {
                    // drain earlier upgrade signals
                }
                withTimeout(2_000L) { upgraded.receive() }
                cancelJob.cancelAndJoin()
                assertTrue(cancelJob.isCancelled)
                assertTrue(caughtCancellation)
            } finally {
                acceptJob.cancel()
                for (s in sockets) runCatching { s.close() }
            }
        }
    }

    @Test
    fun repairPurgesPreviousOwnerMediaPreservesNewOwnerCacheAndResetsConnectionState() = runBlocking {
        val dir = java.nio.file.Files.createTempDirectory("repair-owner-switch-test").toFile()
        val prevState = EchoMuseRuntime.state.value
        val sockets = java.util.Collections.synchronizedList(mutableListOf<java.net.Socket>())

        fun readWsBinaryFrame(inp: java.io.InputStream): ByteArray? {
            val b0 = inp.read()
            if (b0 < 0) return null
            val b1 = inp.read()
            if (b1 < 0) return null
            val masked = (b1 and 0x80) != 0
            var len = b1 and 0x7F
            if (len == 126) {
                val hi = inp.read()
                val lo = inp.read()
                if (hi < 0 || lo < 0) return null
                len = (hi shl 8) or lo
            } else if (len == 127) {
                var v = 0L
                repeat(8) {
                    val x = inp.read()
                    if (x < 0) return null
                    v = (v shl 8) or x.toLong()
                }
                len = v.toInt()
            }
            val mask = ByteArray(4)
            if (masked) {
                var r = 0
                while (r < 4) {
                    val n = inp.read(mask, r, 4 - r)
                    if (n < 0) return null
                    r += n
                }
            }
            val data = ByteArray(len)
            var read = 0
            while (read < len) {
                val n = inp.read(data, read, len - read)
                if (n < 0) return null
                read += n
            }
            if (masked) {
                for (i in data.indices) data[i] = (data[i].toInt() xor mask[i and 3].toInt()).toByte()
            }
            return if ((b0 and 0x0F) == 0x08) null else data
        }

        fun writeWsBinaryFrame(out: java.io.OutputStream, payload: ByteArray) {
            out.write(0x82)
            when {
                payload.size < 126 -> out.write(payload.size)
                payload.size <= 0xFFFF -> {
                    out.write(126)
                    out.write((payload.size ushr 8) and 0xFF)
                    out.write(payload.size and 0xFF)
                }
                else -> error("frame too large for test")
            }
            out.write(payload)
            out.flush()
        }

        fun decodeClientPath(serviceRequestBytes: ByteArray): Pair<Long, String> {
            var sfBytes = ByteArray(0)
            var off = 0
            while (off < serviceRequestBytes.size) {
                val (fn, wt, next) = NoiseProto.readKey(serviceRequestBytes, off)
                off = if (fn == 2 && wt == NoiseProto.WIRE_DELIMITED) {
                    val (b, n) = NoiseProto.readDelimited(serviceRequestBytes, next)
                    sfBytes = b
                    n
                } else {
                    NoiseProto.skipField(serviceRequestBytes, next, wt)
                }
            }
            var streamId = 0L
            var reqBytes = ByteArray(0)
            off = 0
            while (off < sfBytes.size) {
                val (fn, wt, next) = NoiseProto.readKey(sfBytes, off)
                off = when {
                    fn == 1 && wt == NoiseProto.WIRE_VARINT -> {
                        val (v, n) = NoiseProto.readVarint(sfBytes, next)
                        streamId = v
                        n
                    }
                    fn == 2 && wt == NoiseProto.WIRE_DELIMITED -> {
                        val (b, n) = NoiseProto.readDelimited(sfBytes, next)
                        reqBytes = b
                        n
                    }
                    else -> NoiseProto.skipField(sfBytes, next, wt)
                }
            }
            var path = ""
            off = 0
            while (off < reqBytes.size) {
                val (fn, wt, next) = NoiseProto.readKey(reqBytes, off)
                off = if (fn == 2 && wt == NoiseProto.WIRE_DELIMITED) {
                    val (b, n) = NoiseProto.readDelimited(reqBytes, next)
                    path = String(b, Charsets.UTF_8)
                    n
                } else {
                    NoiseProto.skipField(reqBytes, next, wt)
                }
            }
            return streamId to path
        }

        fun encodeServerResponse(streamId: Long, status: Int, body: ByteArray): ByteArray {
            val resp = NoiseProto.int32Field(1, status) +
                NoiseProto.bytesField(3, body) +
                NoiseProto.boolField(4, true)
            val sf = NoiseProto.int64Field(1, streamId) + NoiseProto.delimitedField(3, resp)
            return NoiseProto.bytesField(1, sf)
        }

        val responderHandler = java.util.concurrent.atomic.AtomicReference<(String) -> Pair<Int, ByteArray>> { 404 to ByteArray(0) }

        java.net.ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1")).use { server ->
            val acceptJob = launch(Dispatchers.IO) {
                while (isActive) {
                    val sock = try {
                        server.accept()
                    } catch (_: Exception) {
                        break
                    }
                    sockets.add(sock)
                    launch(Dispatchers.IO) {
                        try {
                            val inp = sock.getInputStream()
                            val out = sock.getOutputStream()
                            val lineBuf = StringBuilder()
                            var wsKey = ""
                            while (true) {
                                val ch = inp.read()
                                if (ch < 0) return@launch
                                if (ch == '\n'.code) {
                                    val line = lineBuf.toString().trimEnd('\r')
                                    lineBuf.clear()
                                    if (line.isEmpty()) break
                                    if (line.startsWith("Sec-WebSocket-Key:", ignoreCase = true)) {
                                        wsKey = line.substringAfter(':').trim()
                                    }
                                } else {
                                    lineBuf.append(ch.toChar())
                                }
                            }
                            val accept = java.util.Base64.getEncoder().encodeToString(
                                java.security.MessageDigest.getInstance("SHA-1")
                                    .digest((wsKey + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray(Charsets.US_ASCII))
                            )
                            val hs = "HTTP/1.1 101 Switching Protocols\r\n" +
                                "Upgrade: websocket\r\n" +
                                "Connection: Upgrade\r\n" +
                                "Sec-WebSocket-Accept: $accept\r\n\r\n"
                            out.write(hs.toByteArray(Charsets.US_ASCII))
                            out.flush()

                            val resp = NoiseXX.Responder().apply { initialize() }
                            val msg1 = readWsBinaryFrame(inp) ?: return@launch
                            writeWsBinaryFrame(out, resp.readMessage1AndWriteMessage2(msg1))
                            val msg3 = readWsBinaryFrame(inp) ?: return@launch
                            resp.readMessage3(msg3)
                            val (sendCipher, recvCipher) = resp.split()
                            val frameDec = NoiseFraming.Decoder()

                            while (true) {
                                val ct = readWsBinaryFrame(inp) ?: break
                                val pt = recvCipher.decryptWithAd(ByteArray(0), ct)
                                val assembled = frameDec.decode(pt) ?: continue
                                val (sid, path) = decodeClientPath(assembled)
                                val (status, body) = responderHandler.get().invoke(path)
                                val env = encodeServerResponse(sid, status, body)
                                for (chunk in NoiseFraming.encodeNoiseFrames(env)) {
                                    writeWsBinaryFrame(out, sendCipher.encryptWithAd(ByteArray(0), chunk))
                                }
                            }
                        } catch (_: Exception) {
                        }
                    }
                }
            }

            val client = OkHttpClient.Builder()
                .proxy(java.net.Proxy.NO_PROXY)
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
            val wsUrl = "ws://127.0.0.1:${server.localPort}/v1/noise?vm_id=vm-1"
            val desc = DeviceDescription("gadget-112233", "Test", "0.1.0", guide = "guide")

            // Exercise the recovery chat on the loopback VM. Never send a real task request.
            val recoveryPaths = java.util.Collections.synchronizedList(mutableListOf<String>())
            responderHandler.set { path ->
                if (path.isNotEmpty()) recoveryPaths.add(path)
                when (path) {
                    "/chat/stream" -> 200 to """{"result":{"message_id":"user1"}}""".toByteArray()
                    "/chat/subscribe" -> 200 to ("""{"type":"event","event":"message.assistant","payload":{"session_id":"side","id":"reply1","reply_to_message_id":"user1"}}""" + "\n").toByteArray()
                    "/api/voice/tts-stream?message_id=reply1" -> 200 to byteArrayOf(1, 2, 3)
                    else -> 404 to ByteArray(0)
                }
            }
            val recoveryStop = CompletableDeferred<Unit>()
            val recoverySession = LinkSession("127.0.0.1", "vm-1", "test", desc, registerDevice = false,
                httpClient = client, noiseUrlOverride = wsUrl)
            val recoveryJob = launch { recoverySession.run(recoveryStop) }
            try {
                recoverySession.waitTransportReady(5_000L)
                val audio = withTimeout(5_000L) { RecoveryChat.explanation(recoverySession, "side") }
                assertArrayEquals(byteArrayOf(1, 2, 3), audio)
                assertEquals(listOf("/chat/stream", "/chat/subscribe", "/api/voice/tts-stream?message_id=reply1"),
                    recoveryPaths.toList())
            } finally {
                recoveryStop.complete(Unit)
                recoveryJob.join()
            }

            suspend fun syncWithMockSession(store: GadgetStateStore, ownerKey: String, onUpdate: (AvatarAssets) -> Unit = {}): AvatarAssets {
                val stop = CompletableDeferred<Unit>()
                val sess = LinkSession(
                    noiseHost = "127.0.0.1",
                    vmId = "vm-1",
                    vmAuthToken = "vm-tok",
                    device = desc,
                    registerDevice = false,
                    ownerGuard = { store.pairingMatchesOwner(ownerKey) },
                    httpClient = client,
                    noiseUrlOverride = wsUrl,
                )
                val job = launch { sess.run(stop) }
                try {
                    sess.waitTransportReady(5_000L)
                    return AvatarSync.sync(sess, store.dir, ownerKey, onUpdate)
                } finally {
                    stop.complete(Unit)
                    job.join()
                }
            }

            val stillUrlA = "/api/gadget/identity/avatar?owner=a&media=still"
            val idleUrlA = "/api/gadget/identity/avatar?owner=a&media=idle"
            val stillUrlB = "/api/gadget/identity/avatar?owner=b&media=still"
            val stillUrlC = "/api/gadget/identity/avatar?owner=c&media=still"
            val idleUrlC = "/api/gadget/identity/avatar?owner=c&media=idle"

            try {
                val store = GadgetStateStore(dir)
                val pairingA = SavedPairing("acc-a", "ref-a", "device", "user-a", "", "", "", 0, "", "gadget-112233", pairingId = "owner-a")
                store.saveNewPairing(pairingA)
                val ownerA = store.loadPairing()!!.ownerKey()

                // 1. Owner A syncs both still image and idle video clip.
                responderHandler.set { path ->
                    when (path) {
                        "/api/gadget/identity" -> 200 to JSONObject()
                            .put("ok", true)
                            .put("result", JSONObject()
                                .put("updated_ms", 100L)
                                .put("avatar", JSONObject()
                                    .put("image", JSONObject().put("dark", stillUrlA))
                                    .put("video_variants", JSONObject().put("idle", JSONObject().put("dark", idleUrlA)))))
                            .toString().toByteArray(Charsets.UTF_8)
                        stillUrlA -> 200 to "A-image".toByteArray(Charsets.UTF_8)
                        idleUrlA -> 200 to "A-idle".toByteArray(Charsets.UTF_8)
                        else -> 404 to ByteArray(0)
                    }
                }
                val assetsA = syncWithMockSession(store, ownerA)
                assertEquals("A-image", assetsA.stillFile?.readText())
                assertEquals("A-idle", assetsA.idleClip?.readText())

                EchoMuseRuntime.attachStoreForTest(
                    store,
                    prevState.copy(
                        initialized = true,
                        hasSdkToken = true,
                        isPaired = true,
                        pairedOwnerKey = ownerA,
                        pairedUsername = "user-a",
                        museName = "Name-A",
                        linkConnected = true,
                        linkStatusText = "Name-A 接続済み",
                        pinnedNotice = "A notice",
                        transcriptText = "A transcript",
                        avatarAssets = assetsA,
                    ),
                )

                // 2. Direct re-pairing to Owner B (still-only, no idle video) — verifies Findings #7 & #9.
                val pairingB = pairingA.copy(accessToken = "acc-b", refreshToken = "ref-b", username = "user-b", pairingId = "owner-b")
                store.saveNewPairing(pairingB)
                val ownerB = store.loadPairing()!!.ownerKey()
                EchoMuseRuntime.handlePairingCompleted()

                val afterPairB = EchoMuseRuntime.state.value
                assertEquals(ownerB, afterPairB.pairedOwnerKey)
                assertEquals("Muse", afterPairB.museName)
                assertFalse(afterPairB.linkConnected)
                assertEquals("Muse 接続待機中", afterPairB.linkStatusText)
                assertEquals("", afterPairB.pinnedNotice)
                assertEquals("", afterPairB.transcriptText)
                assertFalse(afterPairB.avatarAssets.hasAnyMedia)
                assertFalse(java.io.File(dir, "avatar/idle.mp4").exists())

                responderHandler.set { path ->
                    when (path) {
                        "/api/gadget/identity" -> 200 to JSONObject()
                            .put("ok", true)
                            .put("result", JSONObject()
                                .put("updated_ms", 200L)
                                .put("avatar", JSONObject()
                                    .put("image", JSONObject().put("dark", stillUrlB))))
                            .toString().toByteArray(Charsets.UTF_8)
                        stillUrlB -> 200 to "B-image".toByteArray(Charsets.UTF_8)
                        else -> 404 to ByteArray(0)
                    }
                }
                val assetsB = syncWithMockSession(store, ownerB)
                assertEquals("B-image", assetsB.stillFile?.readText())
                assertNull(assetsB.idleClip)

                // Even if an orphan idle.mp4 exists on disk while manifest has_idle=false, loadCached must ignore it.
                val manifestB = JSONObject(java.io.File(dir, "avatar/manifest.json").readText())
                assertFalse(manifestB.getBoolean("has_idle"))
                java.io.File(dir, "avatar/idle.mp4").writeText("stray-A-idle")
                val reloadedB = AvatarSync.loadCached(dir, ownerB)
                assertEquals("B-image", reloadedB.stillFile?.readText())
                assertNull(reloadedB.idleClip)

                // 3. Direct re-pairing to Owner C where AvatarSync completes during the 1.5s delay BEFORE handlePairingCompleted — verifies Finding #8.
                val pairingC = pairingA.copy(accessToken = "acc-c", refreshToken = "ref-c", username = "user-c", pairingId = "owner-c")
                store.saveNewPairing(pairingC)
                val ownerC = store.loadPairing()!!.ownerKey()
                responderHandler.set { path ->
                    when (path) {
                        "/api/gadget/identity" -> 200 to JSONObject()
                            .put("ok", true)
                            .put("result", JSONObject()
                                .put("updated_ms", 300L)
                                .put("avatar", JSONObject()
                                    .put("image", JSONObject().put("dark", stillUrlC))
                                    .put("video_variants", JSONObject().put("idle", JSONObject().put("dark", idleUrlC)))))
                            .toString().toByteArray(Charsets.UTF_8)
                        stillUrlC -> 200 to "C-image".toByteArray(Charsets.UTF_8)
                        idleUrlC -> 200 to "C-idle".toByteArray(Charsets.UTF_8)
                        else -> 404 to ByteArray(0)
                    }
                }
                syncWithMockSession(store, ownerC)
                assertTrue(AvatarSync.loadCached(dir, ownerC).hasAnyMedia)

                EchoMuseRuntime.handlePairingCompleted()
                val afterPairC = EchoMuseRuntime.state.value
                assertEquals(ownerC, afterPairC.pairedOwnerKey)
                assertTrue("New owner's pre-synced avatar must be preserved across completion callback", afterPairC.avatarAssets.hasAnyMedia)
                assertEquals(ownerC, afterPairC.avatarAssets.ownerKey)
                assertEquals("C-image", afterPairC.avatarAssets.stillFile?.readText())
                assertEquals("C-idle", afterPairC.avatarAssets.idleClip?.readText())

                // 4. Same owner C removes idle video -> idle.mp4 must be deleted and cleared.
                responderHandler.set { path ->
                    when (path) {
                        "/api/gadget/identity" -> 200 to JSONObject()
                            .put("ok", true)
                            .put("result", JSONObject()
                                .put("updated_ms", 301L)
                                .put("avatar", JSONObject()
                                    .put("image", JSONObject().put("dark", stillUrlC))))
                            .toString().toByteArray(Charsets.UTF_8)
                        stillUrlC -> 200 to "C-image-v2".toByteArray(Charsets.UTF_8)
                        else -> 404 to ByteArray(0)
                    }
                }
                val updatedC = syncWithMockSession(store, ownerC)
                assertEquals("C-image-v2", updatedC.stillFile?.readText())
                assertNull(updatedC.idleClip)
                assertFalse(java.io.File(dir, "avatar/idle.mp4").exists())
                assertNull(AvatarSync.loadCached(dir, ownerC).idleClip)

                // 5. Finding #10: Stale NonCancellable end-call from Owner C must never be sent over Owner D's session.
                val pairingD = pairingA.copy(accessToken = "acc-d", refreshToken = "ref-d", username = "user-d", pairingId = "owner-d")
                store.saveNewPairing(pairingD)
                val ownerD = store.loadPairing()!!.ownerKey()
                EchoMuseRuntime.handlePairingCompleted()

                val receivedEndCalls = java.util.Collections.synchronizedList(mutableListOf<String>())
                responderHandler.set { path ->
                    if (path.startsWith("/voice/end-call")) {
                        receivedEndCalls.add(path)
                        200 to JSONObject().put("ok", true).put("result", JSONObject().put("ok", true)).toString().toByteArray(Charsets.UTF_8)
                    } else {
                        404 to ByteArray(0)
                    }
                }

                val stopD = CompletableDeferred<Unit>()
                val sessionD = LinkSession(
                    noiseHost = "127.0.0.1",
                    vmId = "vm-1",
                    vmAuthToken = "vm-tok",
                    device = desc,
                    registerDevice = false,
                    ownerGuard = { store.pairingMatchesOwner(ownerD) },
                    httpClient = client,
                    noiseUrlOverride = wsUrl,
                )
                val jobD = launch { sessionD.run(stopD) }
                try {
                    sessionD.waitTransportReady(5_000L)
                    EchoMuseRuntime.handleControlRegistered(
                        ownerKey = ownerD,
                        pairingUsername = "user-d",
                        vmId = "vm-1",
                        vmAuthToken = "vm-tok",
                        noiseHost = "127.0.0.1",
                        apiRoot = "https://api.muse.ai",
                        session = sessionD,
                        resolvedMuseName = "Name-D",
                    )
                    // Late NonCancellable cleanup from previous Owner C attempts to enqueue and flush.
                    val bodyC = """{"call_id":"call-C","thread_id":"thread-C"}""".toByteArray(Charsets.UTF_8)
                    EchoMuseRuntime.enqueuePendingEndCall(ownerC, "call-C", bodyC)
                    EchoMuseRuntime.flushPendingEndCalls(ownerC)
                    EchoMuseRuntime.flushPendingEndCalls(ownerD)
                    delay(50L)
                    assertEquals("Stale owner end-call must never be routed over new owner's session", emptyList<String>(), receivedEndCalls.toList())

                    // Current owner D's own end-call must still flush normally.
                    val bodyD = """{"call_id":"call-D","thread_id":"thread-D"}""".toByteArray(Charsets.UTF_8)
                    EchoMuseRuntime.enqueuePendingEndCall(ownerD, "call-D", bodyD)
                    EchoMuseRuntime.flushPendingEndCalls(ownerD)
                    assertEquals(1, receivedEndCalls.size)
                } finally {
                    stopD.complete(Unit)
                    jobD.join()
                }

                // 6. Finding #11: handlePairingCompleted arriving mid-AvatarSync (after still.bin, during idle.mp4) must keep still.bin.
                val pairingE = pairingA.copy(accessToken = "acc-e", refreshToken = "ref-e", username = "user-e", pairingId = "owner-e")
                store.saveNewPairing(pairingE)
                val ownerE = store.loadPairing()!!.ownerKey()
                AvatarSync.clearCache(dir)

                val stillUrlE = "/api/gadget/identity/avatar?owner=e&media=still"
                val idleUrlE = "/api/gadget/identity/avatar?owner=e&media=idle"
                val enteredIdleFetch = CompletableDeferred<Unit>()
                val releaseIdleFetch = CompletableDeferred<Unit>()

                responderHandler.set { path ->
                    when (path) {
                        "/api/gadget/identity" -> 200 to JSONObject()
                            .put("ok", true)
                            .put("result", JSONObject()
                                .put("updated_ms", 500L)
                                .put("avatar", JSONObject()
                                    .put("image", JSONObject().put("dark", stillUrlE))
                                    .put("video_variants", JSONObject().put("idle", JSONObject().put("dark", idleUrlE)))))
                            .toString().toByteArray(Charsets.UTF_8)
                        stillUrlE -> 200 to "E-still".toByteArray(Charsets.UTF_8)
                        idleUrlE -> {
                            enteredIdleFetch.complete(Unit)
                            runBlocking { releaseIdleFetch.await() }
                            200 to "E-idle".toByteArray(Charsets.UTF_8)
                        }
                        else -> 404 to ByteArray(0)
                    }
                }

                val syncJobE = async(Dispatchers.IO) {
                    syncWithMockSession(store, ownerE)
                }
                val assetsE = try {
                    withTimeout(5_000L) { enteredIdleFetch.await() }
                    assertTrue("still.bin must exist before pairing callback", java.io.File(dir, "avatar/still.bin").isFile)

                    EchoMuseRuntime.handlePairingCompleted()
                    assertTrue("still.bin must survive concurrent handlePairingCompleted", java.io.File(dir, "avatar/still.bin").isFile)

                    releaseIdleFetch.complete(Unit)
                    withTimeout(5_000L) { syncJobE.await() }
                } finally {
                    releaseIdleFetch.complete(Unit)
                    if (syncJobE.isActive) syncJobE.cancel()
                }
                assertTrue("still.bin must remain present at sync completion", java.io.File(dir, "avatar/still.bin").isFile)
                assertEquals("E-still", assetsE.stillFile?.readText())
                assertEquals("E-idle", assetsE.idleClip?.readText())
                assertEquals("E-still", AvatarSync.loadCached(dir, ownerE).stillFile?.readText())
                assertEquals("E-idle", AvatarSync.loadCached(dir, ownerE).idleClip?.readText())

                // Finding #19: Unchanged resync and disk reload must preserve stillVersion & idleVersion so MediaPlayer doesn't restart.
                assertTrue(assetsE.stillVersion > 0L && assetsE.idleVersion > 0L)
                responderHandler.set { path ->
                    when (path) {
                        "/api/gadget/identity" -> 200 to JSONObject()
                            .put("ok", true)
                            .put("result", JSONObject()
                                .put("updated_ms", 500L)
                                .put("avatar", JSONObject()
                                    .put("image", JSONObject().put("dark", stillUrlE))
                                    .put("video_variants", JSONObject().put("idle", JSONObject().put("dark", idleUrlE)))))
                            .toString().toByteArray(Charsets.UTF_8)
                        else -> 404 to ByteArray(0)
                    }
                }
                val reloadedDiskE = AvatarSync.loadCached(dir, ownerE)
                assertEquals(assetsE, reloadedDiskE)
                val resyncedE = syncWithMockSession(store, ownerE)
                assertEquals(assetsE, resyncedE)

                // 7. Finding #12: onRegistered firing during handlePairingCompleted's disk load must not revert to waiting state.
                val pairingF = pairingA.copy(accessToken = "acc-f", refreshToken = "ref-f", username = "user-f", pairingId = "owner-f")
                store.saveNewPairing(pairingF)
                val ownerF = store.loadPairing()!!.ownerKey()

                val stopF = CompletableDeferred<Unit>()
                val sessionF = LinkSession(
                    noiseHost = "127.0.0.1",
                    vmId = "vm-1",
                    vmAuthToken = "vm-tok",
                    device = desc,
                    registerDevice = false,
                    ownerGuard = { store.pairingMatchesOwner(ownerF) },
                    httpClient = client,
                    noiseUrlOverride = wsUrl,
                )
                val jobF = launch { sessionF.run(stopF) }
                try {
                    sessionF.waitTransportReady(5_000L)
                    EchoMuseRuntime.handlePairingCompleted(
                        onDuringDiskLoadForTest = {
                            EchoMuseRuntime.handleControlRegistered(
                                ownerKey = ownerF,
                                pairingUsername = "user-f",
                                vmId = "vm-1",
                                vmAuthToken = "vm-tok",
                                noiseHost = "127.0.0.1",
                                apiRoot = "https://api.muse.ai",
                                session = sessionF,
                                resolvedMuseName = "Name-F",
                            )
                        },
                    )
                    val afterPairF = EchoMuseRuntime.state.value
                    assertTrue("linkConnected must stay true after concurrent registration", afterPairF.linkConnected)
                    assertEquals("Name-F", afterPairF.museName)
                    assertEquals("Name-F 接続済み", afterPairF.linkStatusText)
                    assertTrue(sessionF.isReadyAndOpen)
                } finally {
                    stopF.complete(Unit)
                    jobF.join()
                }

                // 8. Finding #13: Parallel flushPendingEndCalls coroutines against a slow responder send /voice/end-call only once.
                val pairingG = pairingA.copy(accessToken = "acc-g", refreshToken = "ref-g", username = "user-g", pairingId = "owner-g")
                store.saveNewPairing(pairingG)
                val ownerG = store.loadPairing()!!.ownerKey()
                EchoMuseRuntime.handlePairingCompleted()
                val slowEndCallCount = java.util.concurrent.atomic.AtomicInteger(0)
                responderHandler.set { path ->
                    if (path.startsWith("/voice/end-call")) {
                        slowEndCallCount.incrementAndGet()
                        Thread.sleep(60L)
                        200 to JSONObject().put("ok", true).put("result", JSONObject().put("ok", true)).toString().toByteArray(Charsets.UTF_8)
                    } else {
                        404 to ByteArray(0)
                    }
                }
                val stopG = CompletableDeferred<Unit>()
                val sessionG = LinkSession(
                    noiseHost = "127.0.0.1",
                    vmId = "vm-1",
                    vmAuthToken = "vm-tok",
                    device = desc,
                    registerDevice = false,
                    ownerGuard = { store.pairingMatchesOwner(ownerG) },
                    httpClient = client,
                    noiseUrlOverride = wsUrl,
                )
                val jobG = launch { sessionG.run(stopG) }
                try {
                    sessionG.waitTransportReady(5_000L)
                    EchoMuseRuntime.handleControlRegistered(
                        ownerKey = ownerG,
                        pairingUsername = "user-g",
                        vmId = "vm-1",
                        vmAuthToken = "vm-tok",
                        noiseHost = "127.0.0.1",
                        apiRoot = "https://api.muse.ai",
                        session = sessionG,
                        resolvedMuseName = "Name-G",
                    )
                    EchoMuseRuntime.enqueuePendingEndCall(ownerG, "call-G", """{"call_id":"call-G"}""".toByteArray(Charsets.UTF_8))
                    coroutineScope {
                        repeat(6) {
                            launch(Dispatchers.Default) {
                                EchoMuseRuntime.flushPendingEndCalls(ownerG)
                            }
                        }
                    }
                    delay(80L)
                    assertEquals(1, slowEndCallCount.get())
                    assertEquals(0, EchoMuseRuntime.pendingEndCallCountForTest(ownerG))
                } finally {
                    stopG.complete(Unit)
                    jobG.join()
                }

                // 9. Finding #14: Auth unpair occurring during handlePairingCompleted disk load must not show step 3 / NONE.
                val pairingH = pairingA.copy(accessToken = "acc-h", refreshToken = "ref-h", username = "user-h", pairingId = "owner-h")
                store.saveNewPairing(pairingH)
                val ownerH = store.loadPairing()!!.ownerKey()
                EchoMuseRuntime.handlePairingCompleted(
                    expectedOwnerKey = ownerH,
                    onDuringDiskLoadForTest = {
                        store.unpair()
                        EchoMuseRuntime.handleAuthUnpaired("refresh_rejected", "re-pair required")
                    },
                )
                val afterUnpairH = EchoMuseRuntime.state.value
                assertFalse(afterUnpairH.isPaired)
                assertEquals(ErrorSeverity.AUTH_REQUIRED, afterUnpairH.errorSeverity)
                assertNotEquals(3, afterUnpairH.setupOverrideStep)

                // 10. Finding #16: display.card from previous owner I racing with re-pair to owner J must not overwrite J's screen.
                val pairingI = pairingA.copy(accessToken = "acc-i", refreshToken = "ref-i", username = "user-i", pairingId = "owner-i")
                store.saveNewPairing(pairingI)
                val ownerI = store.loadPairing()!!.ownerKey()
                EchoMuseRuntime.handlePairingCompleted(expectedOwnerKey = ownerI)
                val pairingJ = pairingA.copy(accessToken = "acc-j", refreshToken = "ref-j", username = "user-j", pairingId = "owner-j")
                lateinit var ownerJ: String
                val cardRes = EchoMuseRuntime.executeDeviceCommand(
                    name = "display.card",
                    params = JSONObject().put("text", "notice of I"),
                    ownerKey = ownerI,
                    onBeforeStateUpdateForTest = {
                        store.saveNewPairing(pairingJ)
                        ownerJ = store.loadPairing()!!.ownerKey()
                        EchoMuseRuntime.handlePairingCompleted(expectedOwnerKey = ownerJ)
                    },
                )
                assertFalse(cardRes.optBoolean("ok", true))
                assertEquals(ownerJ, EchoMuseRuntime.state.value.pairedOwnerKey)
                assertEquals("", EchoMuseRuntime.state.value.pinnedNotice)

                // 11. Finding #17: Stale owner I operations resuming after re-pair to owner K must not delete K's avatar cache or end-call queue.
                store.saveNewPairing(pairingI)
                val ownerI2 = store.loadPairing()!!.ownerKey()
                EchoMuseRuntime.handlePairingCompleted(expectedOwnerKey = ownerI2)
                val pairingK = pairingA.copy(accessToken = "acc-k", refreshToken = "ref-k", username = "user-k", pairingId = "owner-k")
                val stillUrlK = "/api/gadget/identity/avatar?owner=k&media=still"
                responderHandler.set { path ->
                    when (path) {
                        "/api/gadget/identity" -> 200 to JSONObject()
                            .put("ok", true)
                            .put("result", JSONObject()
                                .put("updated_ms", 700L)
                                .put("avatar", JSONObject().put("image", JSONObject().put("dark", stillUrlK))))
                            .toString().toByteArray(Charsets.UTF_8)
                        stillUrlK -> 200 to "K-still".toByteArray(Charsets.UTF_8)
                        else -> 404 to ByteArray(0)
                    }
                }
                lateinit var ownerK: String
                EchoMuseRuntime.refreshStateFromDiskInternal(
                    onBeforeAvatarReconcileForTest = {
                        store.saveNewPairing(pairingK)
                        ownerK = store.loadPairing()!!.ownerKey()
                        runBlocking { syncWithMockSession(store, ownerK) }
                    },
                )
                assertTrue("New owner K's avatar cache must survive stale owner I disk reload", java.io.File(dir, "avatar/still.bin").isFile)
                assertEquals("K-still", AvatarSync.loadCached(dir, ownerK).stillFile?.readText())

                // Also test stale owner I's flushPendingEndCalls resuming after owner L paired and queued call-L.
                store.saveNewPairing(pairingI)
                val ownerI3 = store.loadPairing()!!.ownerKey()
                val stopI3 = CompletableDeferred<Unit>()
                val sessionI3 = LinkSession(
                    noiseHost = "127.0.0.1",
                    vmId = "vm-1",
                    vmAuthToken = "vm-tok",
                    device = desc,
                    registerDevice = false,
                    ownerGuard = { store.pairingMatchesOwner(ownerI3) },
                    httpClient = client,
                    noiseUrlOverride = wsUrl,
                )
                val jobI3 = launch { sessionI3.run(stopI3) }
                try {
                    sessionI3.waitTransportReady(5_000L)
                    EchoMuseRuntime.handleControlRegistered(
                        ownerKey = ownerI3,
                        pairingUsername = "user-i",
                        vmId = "vm-1",
                        vmAuthToken = "vm-tok",
                        noiseHost = "127.0.0.1",
                        apiRoot = "https://api.muse.ai",
                        session = sessionI3,
                        resolvedMuseName = "Name-I",
                    )
                    val pairingL = pairingA.copy(accessToken = "acc-l", refreshToken = "ref-l", username = "user-l", pairingId = "owner-l")
                    lateinit var ownerL: String
                    EchoMuseRuntime.flushPendingEndCalls(
                        ownerKey = ownerI3,
                        onBeforeSnapshotLockForTest = {
                            store.saveNewPairing(pairingL)
                            ownerL = store.loadPairing()!!.ownerKey()
                            EchoMuseRuntime.enqueuePendingEndCall(ownerL, "call-L", """{"call_id":"call-L"}""".toByteArray(Charsets.UTF_8))
                        },
                    )
                    assertEquals("New owner L's queued end-call must survive stale owner I flush", 1, EchoMuseRuntime.pendingEndCallCountForTest(ownerL))
                } finally {
                    stopI3.complete(Unit)
                    jobI3.join()
                }

                // 12. Finding #18: Closed or older session for the same owner must never overwrite a newer active session.
                val pairingM = pairingA.copy(accessToken = "acc-m", refreshToken = "ref-m", username = "user-m", pairingId = "owner-m")
                store.saveNewPairing(pairingM)
                val ownerM = store.loadPairing()!!.ownerKey()
                EchoMuseRuntime.handlePairingCompleted(expectedOwnerKey = ownerM)

                val stopM1 = CompletableDeferred<Unit>()
                val sessionM1 = LinkSession(
                    noiseHost = "127.0.0.1",
                    vmId = "vm-1",
                    vmAuthToken = "vm-tok",
                    device = desc,
                    registerDevice = false,
                    ownerGuard = { store.pairingMatchesOwner(ownerM) },
                    httpClient = client,
                    noiseUrlOverride = wsUrl,
                )
                val stopM2 = CompletableDeferred<Unit>()
                val sessionM2 = LinkSession(
                    noiseHost = "127.0.0.1",
                    vmId = "vm-1",
                    vmAuthToken = "vm-tok",
                    device = desc,
                    registerDevice = false,
                    ownerGuard = { store.pairingMatchesOwner(ownerM) },
                    httpClient = client,
                    noiseUrlOverride = wsUrl,
                )
                val jobM1 = launch { sessionM1.run(stopM1) }
                val jobM2 = launch { sessionM2.run(stopM2) }
                try {
                    sessionM1.waitTransportReady(5_000L)
                    sessionM2.waitTransportReady(5_000L)
                    EchoMuseRuntime.handleControlRegistered(ownerM, "user-m", "vm-1", "vm-tok", "127.0.0.1", "https://api.muse.ai", sessionM2, "Active M")
                    // Older still-open sessionM1 delivers late name resolution -> ignored because sessionM2 has higher sessionSeq.
                    EchoMuseRuntime.handleControlRegistered(ownerM, "user-m", "vm-1", "vm-tok", "127.0.0.1", "https://api.muse.ai", sessionM1, "Older Open M")
                    assertEquals("Active M 接続済み", EchoMuseRuntime.state.value.linkStatusText)
                    assertTrue(EchoMuseRuntime.state.value.linkConnected)

                    // Close sessionM1 and deliver late name resolution from closed session -> ignored.
                    stopM1.complete(Unit)
                    jobM1.join()
                    EchoMuseRuntime.handleControlRegistered(ownerM, "user-m", "vm-1", "vm-tok", "127.0.0.1", "https://api.muse.ai", sessionM1, "Late Closed M")
                    EchoMuseRuntime.refreshStateFromDisk()
                    assertTrue(sessionM2.isReadyAndOpen)
                    assertTrue(EchoMuseRuntime.state.value.linkConnected)
                    assertEquals("Active M 接続済み", EchoMuseRuntime.state.value.linkStatusText)
                } finally {
                    stopM1.complete(Unit)
                    stopM2.complete(Unit)
                    jobM1.join()
                    jobM2.join()
                }
            } finally {
                EchoMuseRuntime.attachStoreForTest(null, prevState)
                acceptJob.cancel()
                synchronized(sockets) {
                    for (s in sockets) runCatching { s.close() }
                }
                dir.deleteRecursively()
            }
        }
        Unit
    }

    @Test
    fun queryOnlyRedirectHugeRetryAfterBlankRefreshAuthBackoffAndEndCallTimeout() = runBlocking {
        // Finding #20: Query-only WebSocket Location preserves original path.
        assertEquals(
            "wss://example.org/v1/noise?vm_id=b",
            MuseApi.resolveSameOrigin("wss://example.org/v1/noise?vm_id=a", "?vm_id=b"),
        )
        assertNull(MuseApi.resolveSameOrigin("wss://example.org/v1/noise?vm_id=a", "https://example.org/v1/noise?vm_id=b"))

        // Finding #21: AuthRejectionGate allows 1 immediate retry on first rotated 401, then backs off 15s -> 30s -> 60s.
        val authGate = AuthRejectionGate()
        assertTrue(authGate.onFetchStatus("owner-1", 401))
        assertEquals(0L, authGate.delayAfterRefreshMs("owner-1", rotated = true, refreshStatus = 200))
        assertTrue(authGate.onFetchStatus("owner-1", 401))
        assertEquals(15_000L, authGate.delayAfterRefreshMs("owner-1", rotated = true, refreshStatus = 200))
        assertTrue(authGate.onFetchStatus("owner-1", 401))
        assertEquals(30_000L, authGate.delayAfterRefreshMs("owner-1", rotated = true, refreshStatus = 200))
        assertTrue(authGate.onFetchStatus("owner-1", 401))
        assertEquals(60_000L, authGate.delayAfterRefreshMs("owner-1", rotated = true, refreshStatus = 200))
        assertFalse(authGate.onFetchStatus("owner-1", 200))
        assertTrue(authGate.onFetchStatus("owner-1", 401))
        assertEquals(0L, authGate.delayAfterRefreshMs("owner-1", rotated = true, refreshStatus = 200))

        // Findings #23 & #24: Blank refresh tokens are rejected as NO_ANSWER; 503 with huge Retry-After does not throw.
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val mode = java.util.concurrent.atomic.AtomicReference("503_huge")
        server.createContext("/") { ex ->
            when (mode.get()) {
                "503_huge" -> {
                    ex.responseHeaders.add("Retry-After", "9999999999")
                    ex.sendResponseHeaders(503, 0)
                    ex.responseBody.close()
                }
                "200_blank" -> {
                    val body = """{"access_token":"   ","refresh_token":"next-r"}""".toByteArray(Charsets.UTF_8)
                    ex.responseHeaders.add("Content-Type", "application/json")
                    ex.sendResponseHeaders(200, body.size.toLong())
                    ex.responseBody.use { it.write(body) }
                }
            }
        }
        server.start()
        val dir = java.nio.file.Files.createTempDirectory("edge-api-test").toFile()
        try {
            val client = OkHttpClient.Builder()
                .proxy(java.net.Proxy.NO_PROXY)
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
            val base = "http://127.0.0.1:${server.address.port}"

            val wake503 = MuseApi.wakeVm("tok", "vm-1", base, client)
            assertEquals(503, wake503.status)
            assertEquals(86400.0, wake503.retryAfterSeconds!!, 0.001)

            val ref503 = MuseApi.refreshDeviceToken("ref", "gadget-112233", base, client = client)
            assertEquals(503, ref503.status)
            assertNull(ref503.accessToken)

            mode.set("200_blank")
            val store = GadgetStateStore(dir)
            val saved = SavedPairing("valid-a", "valid-r", "device", "", "", "", "", 0, "", "gadget-112233", pairingId = "p1")
            store.saveNewPairing(saved)
            val rotRes = store.rotate(saved) {
                MuseApi.refreshDeviceToken("valid-r", "gadget-112233", base, client = client)
            }
            assertEquals(false to MuseApi.NO_ANSWER, rotRes)
            assertEquals(saved, store.loadPairing())
            assertTrue(java.io.File(dir, ".rotation.json").isFile)
        } finally {
            server.stop(0)
            dir.deleteRecursively()
        }

        // Finding #22: Timeout on /voice/end-call increments attempts to 3 (then evicts) without cancelling caller coroutine.
        val timeoutDir = java.nio.file.Files.createTempDirectory("endcall-timeout-test").toFile()
        val prevState = EchoMuseRuntime.state.value
        val sockets = java.util.Collections.synchronizedList(mutableListOf<java.net.Socket>())
        java.net.ServerSocket(0, 4, java.net.InetAddress.getByName("127.0.0.1")).use { wsServer ->
            val acceptJob = launch(Dispatchers.IO) {
                while (isActive) {
                    val sock = try { wsServer.accept() } catch (_: Exception) { break }
                    sockets.add(sock)
                    launch(Dispatchers.IO) {
                        try {
                            val inp = sock.getInputStream()
                            val out = sock.getOutputStream()
                            val lineBuf = StringBuilder()
                            var wsKey = ""
                            while (true) {
                                val ch = inp.read()
                                if (ch < 0) return@launch
                                if (ch == '\n'.code) {
                                    val line = lineBuf.toString().trimEnd('\r')
                                    lineBuf.clear()
                                    if (line.isEmpty()) break
                                    if (line.startsWith("Sec-WebSocket-Key:", ignoreCase = true)) wsKey = line.substringAfter(':').trim()
                                } else lineBuf.append(ch.toChar())
                            }
                            val accept = java.util.Base64.getEncoder().encodeToString(
                                java.security.MessageDigest.getInstance("SHA-1")
                                    .digest((wsKey + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray(Charsets.US_ASCII))
                            )
                            out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n").toByteArray(Charsets.US_ASCII))
                            out.flush()
                            // Complete Noise XX handshake, then never answer requests so request(timeoutMs) times out!
                            fun readFrame(): ByteArray? {
                                val b0 = inp.read(); if (b0 < 0) return null
                                val b1 = inp.read(); if (b1 < 0) return null
                                val masked = (b1 and 0x80) != 0
                                var len = b1 and 0x7F
                                if (len == 126) len = (inp.read() shl 8) or inp.read()
                                val mask = ByteArray(4)
                                if (masked) { var r = 0; while (r < 4) r += inp.read(mask, r, 4 - r) }
                                val data = ByteArray(len)
                                var r = 0; while (r < len) r += inp.read(data, r, len - r)
                                if (masked) for (i in data.indices) data[i] = (data[i].toInt() xor mask[i and 3].toInt()).toByte()
                                return data
                            }
                            val resp = NoiseXX.Responder().apply { initialize() }
                            val msg1 = readFrame() ?: return@launch
                            val msg2 = resp.readMessage1AndWriteMessage2(msg1)
                            out.write(0x82); out.write(msg2.size); out.write(msg2); out.flush()
                            val msg3 = readFrame() ?: return@launch
                            resp.readMessage3(msg3)
                            while (inp.read() >= 0) { /* stall requests to trigger TimeoutCancellationException */ }
                        } catch (_: Exception) {}
                    }
                }
            }
            try {
                val store = GadgetStateStore(timeoutDir)
                val p = SavedPairing("a", "r", "device", "u", "", "", "", 0, "", "gadget-112233", pairingId = "owner-t")
                store.saveNewPairing(p)
                val ownerT = store.loadPairing()!!.ownerKey()
                EchoMuseRuntime.attachStoreForTest(store)
                val stopT = CompletableDeferred<Unit>()
                val sessT = LinkSession(
                    noiseHost = "127.0.0.1",
                    vmId = "vm-1",
                    vmAuthToken = "vm-tok",
                    device = DeviceDescription("gadget-112233", "Test", "0.1.0", guide = "guide"),
                    registerDevice = false,
                    ownerGuard = { store.pairingMatchesOwner(ownerT) },
                    httpClient = OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY).build(),
                    noiseUrlOverride = "ws://127.0.0.1:${wsServer.localPort}/v1/noise?vm_id=vm-1",
                )
                val jobT = launch { sessT.run(stopT) }
                try {
                    sessT.waitTransportReady(5_000L)
                    EchoMuseRuntime.handleControlRegistered(ownerT, "u", "vm-1", "vm-tok", "127.0.0.1", "https://api.muse.ai", sessT, "Muse")
                    EchoMuseRuntime.enqueuePendingEndCall(
                        ownerT,
                        "call-timeout",
                        """{"call_id":"call-timeout"}""".toByteArray(Charsets.UTF_8),
                        autoFlush = false,
                    )
                    assertEquals(1, EchoMuseRuntime.pendingEndCallCountForTest(ownerT))
                    // 3 timeouts increment attempts 0->1->2->evicted without cancelling the caller coroutine.
                    EchoMuseRuntime.flushPendingEndCalls(ownerT, requestTimeoutMs = 40L)
                    assertTrue(isActive)
                    assertEquals(1, EchoMuseRuntime.pendingEndCallCountForTest(ownerT))
                    EchoMuseRuntime.flushPendingEndCalls(ownerT, requestTimeoutMs = 40L)
                    assertEquals(1, EchoMuseRuntime.pendingEndCallCountForTest(ownerT))
                    EchoMuseRuntime.flushPendingEndCalls(ownerT, requestTimeoutMs = 40L)
                    assertTrue(isActive)
                    assertEquals(0, EchoMuseRuntime.pendingEndCallCountForTest(ownerT))
                } finally {
                    stopT.complete(Unit)
                    jobT.join()
                }
            } finally {
                EchoMuseRuntime.attachStoreForTest(null, prevState)
                acceptJob.cancel()
                synchronized(sockets) {
                    for (s in sockets) runCatching { s.close() }
                }
                timeoutDir.deleteRecursively()
            }
        }
        Unit
    }

    @Test
    fun webSocketHugeRetryAfterBleUnpairMessageReconnectFailureAndPartialAvatarDeletion() = runBlocking {
        val desc = DeviceDescription("gadget-112233", "Test", "0.1.0", guide = "guide")

        // 1. Finding #24: WebSocket 503 with Retry-After: 9999999999 must not throw uncaught NumberFormatException on OkHttp Dispatcher.
        val uncaught = java.util.Collections.synchronizedList(mutableListOf<Throwable>())
        val prevUncaught = Thread.getDefaultUncaughtExceptionHandler()
        val httpServer = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        httpServer.createContext("/") { ex ->
            ex.responseHeaders.add("Retry-After", "9999999999")
            ex.sendResponseHeaders(503, -1)
            ex.close()
        }
        httpServer.start()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> uncaught.add(e) }
        try {
            val wsUrl503 = "ws://127.0.0.1:${httpServer.address.port}/v1/noise?vm_id=vm-1"
            for (cli in listOf(
                OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY).build(),
                MuseApi.httpClient.newBuilder().proxy(java.net.Proxy.NO_PROXY).build(),
            )) {
                val sess503 = LinkSession(
                    noiseHost = "127.0.0.1",
                    vmId = "vm-1",
                    vmAuthToken = "vm-tok",
                    device = desc,
                    registerDevice = false,
                    httpClient = cli,
                    noiseUrlOverride = wsUrl503,
                )
                val outcome503 = sess503.run(CompletableDeferred())
                delay(60L)
                assertEquals(LinkOutcome.UNREACHABLE, outcome503)
                assertEquals("Uncaught exceptions on OkHttp Dispatcher", emptyList<Throwable>(), uncaught.toList())
            }
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(prevUncaught)
            httpServer.stop(0)
        }

        // 2. Finding #14: Delayed BLE callback after auth unpair must keep the unpair error message instead of "ペアリングが完了しました".
        val dir = java.nio.file.Files.createTempDirectory("round5-regression-test").toFile()
        val prevState = EchoMuseRuntime.state.value
        val sockets = java.util.Collections.synchronizedList(mutableListOf<java.net.Socket>())
        try {
            val store = GadgetStateStore(dir)
            store.saveSdkToken("mgst_" + "A".repeat(43))
            val pairing1 = SavedPairing("acc-1", "ref-1", "device", "user-1", "", "", "", 0, "", "gadget-112233", pairingId = "owner-1")
            store.saveNewPairing(pairing1)
            val owner1 = store.loadPairing()!!.ownerKey()
            EchoMuseRuntime.attachStoreForTest(store)

            store.unpair()
            EchoMuseRuntime.handleAuthUnpaired("refresh_rejected", "デバイストークンが拒否されました。再ペアリングしてください。")
            var pairedCallbackFired = false
            dispatchDelayedBleCompletion(
                alreadyStopped = false,
                expectedOwnerKey = owner1,
                store = store,
                stopServer = EchoMuseRuntime::handleBleServerClosed,
                onPairedSuccess = { pairedCallbackFired = true },
            )
            assertFalse(pairedCallbackFired)
            val afterBleDelay = EchoMuseRuntime.state.value
            assertFalse(afterBleDelay.isPaired)
            assertEquals(2, afterBleDelay.setupOverrideStep)
            assertEquals(ErrorSeverity.AUTH_REQUIRED, afterBleDelay.errorSeverity)
            assertEquals("デバイストークンが拒否されました。再ペアリングしてください。", afterBleDelay.pairingStatusText)

            // Verify matching owner still emits completion message normally.
            store.saveNewPairing(pairing1)
            dispatchDelayedBleCompletion(
                alreadyStopped = false,
                expectedOwnerKey = owner1,
                store = store,
                stopServer = EchoMuseRuntime::handleBleServerClosed,
                onPairedSuccess = { pairedCallbackFired = true },
            )
            assertTrue(pairedCallbackFired)
            assertEquals("ペアリングが完了しました", EchoMuseRuntime.state.value.pairingStatusText)

            // 3 & 4. Findings #18 & #19 over a local Noise XX WebSocket server.
            val acceptWs = java.util.concurrent.atomic.AtomicBoolean(true)
            val responderHandler = java.util.concurrent.atomic.AtomicReference<(String) -> Pair<Int, ByteArray>> { 404 to ByteArray(0) }

            fun readWsFrame(inp: java.io.InputStream): ByteArray? {
                val b0 = inp.read(); if (b0 < 0) return null
                val b1 = inp.read(); if (b1 < 0) return null
                val masked = (b1 and 0x80) != 0
                var len = b1 and 0x7F
                if (len == 126) len = (inp.read() shl 8) or inp.read()
                val mask = ByteArray(4)
                if (masked) { var r = 0; while (r < 4) r += inp.read(mask, r, 4 - r) }
                val data = ByteArray(len)
                var r = 0; while (r < len) r += inp.read(data, r, len - r)
                if (masked) for (i in data.indices) data[i] = (data[i].toInt() xor mask[i and 3].toInt()).toByte()
                return data
            }

            fun writeWsFrame(out: java.io.OutputStream, payload: ByteArray) {
                out.write(0x82)
                if (payload.size < 126) {
                    out.write(payload.size)
                } else {
                    out.write(126)
                    out.write((payload.size ushr 8) and 0xFF)
                    out.write(payload.size and 0xFF)
                }
                out.write(payload)
                out.flush()
            }

            fun decodeReq(framePayload: ByteArray): Pair<Long, String>? {
                var off = 0
                var sfBytes = ByteArray(0)
                while (off < framePayload.size) {
                    val (fn, wt, next) = NoiseProto.readKey(framePayload, off)
                    off = if (fn == 2 && wt == NoiseProto.WIRE_DELIMITED) {
                        val (b, n) = NoiseProto.readDelimited(framePayload, next)
                        sfBytes = b; n
                    } else NoiseProto.skipField(framePayload, next, wt)
                }
                var sid = 0L
                var reqBytes: ByteArray? = null
                off = 0
                while (off < sfBytes.size) {
                    val (fn, wt, next) = NoiseProto.readKey(sfBytes, off)
                    off = when {
                        fn == 1 && wt == NoiseProto.WIRE_VARINT -> { val (v, n) = NoiseProto.readVarint(sfBytes, next); sid = v; n }
                        fn == 2 && wt == NoiseProto.WIRE_DELIMITED -> { val (b, n) = NoiseProto.readDelimited(sfBytes, next); reqBytes = b; n }
                        else -> NoiseProto.skipField(sfBytes, next, wt)
                    }
                }
                val rb = reqBytes ?: return null
                var path = ""
                off = 0
                while (off < rb.size) {
                    val (fn, wt, next) = NoiseProto.readKey(rb, off)
                    off = if (fn == 2 && wt == NoiseProto.WIRE_DELIMITED) {
                        val (b, n) = NoiseProto.readDelimited(rb, next); path = String(b, Charsets.UTF_8); n
                    } else NoiseProto.skipField(rb, next, wt)
                }
                return sid to path
            }

            java.net.ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1")).use { wsServer ->
                val acceptJob = launch(Dispatchers.IO) {
                    while (isActive) {
                        val sock = try { wsServer.accept() } catch (_: Exception) { break }
                        sockets.add(sock)
                        launch(Dispatchers.IO) {
                            try {
                                if (!acceptWs.get()) {
                                    sock.close()
                                    return@launch
                                }
                                val inp = sock.getInputStream()
                                val out = sock.getOutputStream()
                                val lineBuf = StringBuilder()
                                var wsKey = ""
                                while (true) {
                                    val ch = inp.read()
                                    if (ch < 0) return@launch
                                    if (ch == '\n'.code) {
                                        val line = lineBuf.toString().trimEnd('\r')
                                        lineBuf.clear()
                                        if (line.isEmpty()) break
                                        if (line.startsWith("Sec-WebSocket-Key:", ignoreCase = true)) wsKey = line.substringAfter(':').trim()
                                    } else lineBuf.append(ch.toChar())
                                }
                                val accept = java.util.Base64.getEncoder().encodeToString(
                                    java.security.MessageDigest.getInstance("SHA-1")
                                        .digest((wsKey + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray(Charsets.US_ASCII))
                                )
                                out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n").toByteArray(Charsets.US_ASCII))
                                out.flush()
                                val resp = NoiseXX.Responder().apply { initialize() }
                                val msg1 = readWsFrame(inp) ?: return@launch
                                writeWsFrame(out, resp.readMessage1AndWriteMessage2(msg1))
                                val msg3 = readWsFrame(inp) ?: return@launch
                                resp.readMessage3(msg3)
                                val (sendC, recvC) = resp.split()
                                val dec = NoiseFraming.Decoder()
                                while (true) {
                                    val ct = readWsFrame(inp) ?: break
                                    val raw = dec.decode(recvC.decryptWithAd(ByteArray(0), ct)) ?: continue
                                    val (sid, path) = decodeReq(raw) ?: continue
                                    val (st, body) = responderHandler.get().invoke(path)
                                    val respProto = NoiseProto.int32Field(1, st) + NoiseProto.bytesField(3, body) + NoiseProto.boolField(4, true)
                                    val sr = NoiseProto.bytesField(1, NoiseProto.int64Field(1, sid) + NoiseProto.delimitedField(3, respProto))
                                    for (fr in NoiseFraming.encodeNoiseFrames(sr)) {
                                        writeWsFrame(out, sendC.encryptWithAd(ByteArray(0), fr))
                                    }
                                }
                            } catch (_: Exception) {}
                        }
                    }
                }

                try {
                    val wsUrl = "ws://127.0.0.1:${wsServer.localPort}/v1/noise?vm_id=vm-1"
                    val client = OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY).build()
                    EchoMuseRuntime.handlePairingCompleted(expectedOwnerKey = owner1)

                    // 3. Finding #18: Session 1 connects, then loop coroutine is cancelled (e.g. reconnectNow) and Session 2 fails -> must NOT stay connected.
                    val stop1 = CompletableDeferred<Unit>()
                    val sess1 = LinkSession(
                        noiseHost = "127.0.0.1",
                        vmId = "vm-1",
                        vmAuthToken = "vm-tok",
                        device = desc,
                        registerDevice = false,
                        ownerGuard = { store.pairingMatchesOwner(owner1) },
                        httpClient = client,
                        noiseUrlOverride = wsUrl,
                    )
                    val job1 = launch { EchoMuseRuntime.runControlSession(owner1, sess1, stop1) }
                    sess1.waitTransportReady(5_000L)
                    EchoMuseRuntime.handleControlRegistered(owner1, "user-1", "vm-1", "vm-tok", "127.0.0.1", "https://api.muse.ai", sess1, "First session")
                    assertTrue(EchoMuseRuntime.state.value.linkConnected)
                    assertEquals("First session 接続済み", EchoMuseRuntime.state.value.linkStatusText)

                    // Cancel job1 directly (without reconnectNow) and fail next session -> finally + hasLiveControlSession must clear linkConnected.
                    acceptWs.set(false)
                    job1.cancelAndJoin()
                    assertFalse(sess1.isReadyAndOpen)
                    val sess2 = LinkSession(
                        noiseHost = "127.0.0.1",
                        vmId = "vm-1",
                        vmAuthToken = "vm-tok",
                        device = desc,
                        registerDevice = false,
                        ownerGuard = { store.pairingMatchesOwner(owner1) },
                        httpClient = client,
                        noiseUrlOverride = wsUrl,
                    )
                    val out2 = EchoMuseRuntime.runControlSession(owner1, sess2, CompletableDeferred())
                    assertEquals(LinkOutcome.CLOSED, out2)
                    assertFalse(EchoMuseRuntime.state.value.linkConnected)
                    assertEquals("First session 再接続中...", EchoMuseRuntime.state.value.linkStatusText)

                    // Also test reconnectNow() directly from a connected state followed by failed reconnect.
                    acceptWs.set(true)
                    val stop1b = CompletableDeferred<Unit>()
                    val sess1b = LinkSession(
                        noiseHost = "127.0.0.1",
                        vmId = "vm-1",
                        vmAuthToken = "vm-tok",
                        device = desc,
                        registerDevice = false,
                        ownerGuard = { store.pairingMatchesOwner(owner1) },
                        httpClient = client,
                        noiseUrlOverride = wsUrl,
                    )
                    val job1b = launch { EchoMuseRuntime.runControlSession(owner1, sess1b, stop1b) }
                    sess1b.waitTransportReady(5_000L)
                    EchoMuseRuntime.handleControlRegistered(owner1, "user-1", "vm-1", "vm-tok", "127.0.0.1", "https://api.muse.ai", sess1b, "First session")
                    assertTrue(EchoMuseRuntime.state.value.linkConnected)
                    acceptWs.set(false)
                    EchoMuseRuntime.reconnectNow()
                    job1b.cancelAndJoin()
                    val sess2b = LinkSession(
                        noiseHost = "127.0.0.1",
                        vmId = "vm-1",
                        vmAuthToken = "vm-tok",
                        device = desc,
                        registerDevice = false,
                        ownerGuard = { store.pairingMatchesOwner(owner1) },
                        httpClient = client,
                        noiseUrlOverride = wsUrl,
                    )
                    assertEquals(LinkOutcome.CLOSED, EchoMuseRuntime.runControlSession(owner1, sess2b, CompletableDeferred()))
                    assertFalse(EchoMuseRuntime.state.value.linkConnected)
                    assertEquals("First session 再接続中...", EchoMuseRuntime.state.value.linkStatusText)

                    // 4. Finding #19: Deleting idle clip or deleting still image keeps in-memory and manifest versions at 0 across resyncs.
                    acceptWs.set(true)
                    val stopAv = CompletableDeferred<Unit>()
                    val sessAv = LinkSession(
                        noiseHost = "127.0.0.1",
                        vmId = "vm-1",
                        vmAuthToken = "vm-tok",
                        device = desc,
                        registerDevice = false,
                        ownerGuard = { store.pairingMatchesOwner(owner1) },
                        httpClient = client,
                        noiseUrlOverride = wsUrl,
                    )
                    val jobAv = launch { sessAv.run(stopAv) }
                    try {
                        sessAv.waitTransportReady(5_000L)
                        val stillUrl = "/api/gadget/identity/avatar?media=still"
                        val idleUrl = "/api/gadget/identity/avatar?media=idle"

                        fun setIdentity(revMs: Long, withStill: Boolean, withIdle: Boolean) {
                            responderHandler.set { path ->
                                when (path) {
                                    "/api/gadget/identity" -> {
                                        val av = JSONObject()
                                        if (withStill) av.put("image", JSONObject().put("dark", stillUrl))
                                        if (withIdle) av.put("video_variants", JSONObject().put("idle", JSONObject().put("dark", idleUrl)))
                                        200 to JSONObject()
                                            .put("ok", true)
                                            .put("result", JSONObject().put("updated_ms", revMs).put("avatar", av))
                                            .toString().toByteArray(Charsets.UTF_8)
                                    }
                                    stillUrl -> 200 to "still-bytes".toByteArray(Charsets.UTF_8)
                                    idleUrl -> 200 to "idle-bytes".toByteArray(Charsets.UTF_8)
                                    else -> 404 to ByteArray(0)
                                }
                            }
                        }

                        // Both still and idle present.
                        setIdentity(100L, withStill = true, withIdle = true)
                        val both = AvatarSync.sync(sessAv, dir, owner1) {}
                        assertTrue(both.stillVersion > 0L && both.idleVersion > 0L)

                        // Delete idle clip -> idleVersion must immediately be 0L and stay equal on subsequent resync.
                        setIdentity(200L, withStill = true, withIdle = false)
                        val noIdle = AvatarSync.sync(sessAv, dir, owner1) {}
                        assertNull(noIdle.idleClip)
                        assertEquals(0L, noIdle.idleVersion)
                        assertTrue(noIdle.stillVersion > 0L)
                        assertEquals(noIdle, AvatarSync.loadCached(dir, owner1))
                        var noIdleUpdates = 0
                        val noIdleResync = AvatarSync.sync(sessAv, dir, owner1) { noIdleUpdates++ }
                        assertEquals(0, noIdleUpdates)
                        assertEquals(noIdle, noIdleResync)

                        // Re-add idle, then delete still -> stillVersion must immediately be 0L and stay equal on subsequent resync.
                        setIdentity(300L, withStill = true, withIdle = true)
                        val bothAgain = AvatarSync.sync(sessAv, dir, owner1) {}
                        assertTrue(bothAgain.stillVersion > 0L && bothAgain.idleVersion > 0L)

                        setIdentity(400L, withStill = false, withIdle = true)
                        val noStill = AvatarSync.sync(sessAv, dir, owner1) {}
                        assertNull(noStill.stillFile)
                        assertEquals(0L, noStill.stillVersion)
                        assertTrue(noStill.idleVersion > 0L)
                        assertEquals(noStill, AvatarSync.loadCached(dir, owner1))
                        var noStillUpdates = 0
                        val noStillResync = AvatarSync.sync(sessAv, dir, owner1) { noStillUpdates++ }
                        assertEquals(0, noStillUpdates)
                        assertEquals(noStill, noStillResync)
                    } finally {
                        stopAv.complete(Unit)
                        jobAv.join()
                    }
                } finally {
                    acceptJob.cancel()
                    synchronized(sockets) {
                        for (s in sockets) runCatching { s.close() }
                    }
                }
            }
        } finally {
            EchoMuseRuntime.attachStoreForTest(null, prevState)
            dir.deleteRecursively()
        }
        Unit
    }
}
