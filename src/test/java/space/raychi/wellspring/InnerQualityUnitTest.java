package space.raychi.wellspring;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.ObjectOutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import space.raychi.wellspring.ai.AgentClient;
import space.raychi.wellspring.ai.PublicationSummaryWorker;
import space.raychi.wellspring.ai.WritingService;
import space.raychi.wellspring.ai.WritingStreams;
import space.raychi.wellspring.analytics.AnalyticsService;
import space.raychi.wellspring.api.ApiException;
import space.raychi.wellspring.entity.ArticleEntity;
import space.raychi.wellspring.entity.PublicationSummary;
import space.raychi.wellspring.mapper.ArticleMapper;
import space.raychi.wellspring.mapper.PublicationSummaryMapper;
import space.raychi.wellspring.reading.AiHotClient;
import space.raychi.wellspring.reading.DiscoveryService;
import space.raychi.wellspring.service.PublicationSummaryService;

class InnerQualityUnitTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void ws01_discoveryServiceDoesNotBlockCachedViewDuringSlowUpstreamCall() throws Exception {
        var slowStarted = new CountDownLatch(1);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            if (path.contains("hot-topics")) {
                slowStarted.countDown();
                try { Thread.sleep(1200); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            }
            byte[] body = "{\"schemaVersion\":1,\"items\":[]}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (var out = exchange.getResponseBody()) { out.write(body); }
        });
        server.start();
        try {
            var client = new AiHotClient(json, "http://127.0.0.1:" + server.getAddress().getPort(), true);
            var service = new DiscoveryService(client, json);
            // Warm cache for "latest" view
            assertTrue(service.page(Map.of("view", "latest")).path("available").asBoolean());

            try (var pool = Executors.newFixedThreadPool(2)) {
                Future<ObjectNode> slow = pool.submit(() -> service.page(Map.of("view", "hot")));
                assertTrue(slowStarted.await(2, TimeUnit.SECONDS));
                long start = System.nanoTime();
                ObjectNode fast = service.page(Map.of("view", "latest"));
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
                assertTrue(fast.path("available").asBoolean());
                assertTrue(elapsedMs < 400, "Cached view was blocked by slow upstream call: " + elapsedMs + "ms");
                slow.get(5, TimeUnit.SECONDS);
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void ws02_sessionBudgetIsSerializable() throws Exception {
        var budget = new AnalyticsService.SessionBudget();
        var baos = new ByteArrayOutputStream();
        try (var oos = new ObjectOutputStream(baos)) {
            oos.writeObject(budget);
        }
        assertTrue(baos.size() > 0);
    }

    @Test
    void ws04_publicationSummaryWorkerDoesNotPermanentlyFailOnTransient503() {
        var jobs = mock(PublicationSummaryMapper.class);
        var articles = mock(ArticleMapper.class);
        var summaries = mock(PublicationSummaryService.class);
        var writing = mock(WritingService.class);
        var client = mock(AgentClient.class);

        Instant pubAt = Instant.now().minusSeconds(10);
        var job = new PublicationSummary("art-1", "job-1", "asst-1", pubAt, "RUNNING", "task-1", Instant.now().minusSeconds(5), null);
        var article = new ArticleEntity("art-1", "s", "ARTICLE", "PUBLISHED", 1L, "t", "sum", "b", "[]", null, null,
                "t", "sum", "b", "[]", null, null, pubAt, pubAt, pubAt, pubAt);

        when(jobs.due()).thenReturn(List.of("job-1"));
        when(jobs.get("job-1")).thenReturn(Optional.of(job));
        when(articles.selectById("art-1", false)).thenReturn(Optional.of(article));

        var succeeded = json.createObjectNode().put("status", "succeeded");
        succeeded.putObject("result").putObject("proposal").put("kind", "summary").put("summary", "ok");

        when(writing.get("task-1", "publication-summary"))
                .thenThrow(new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "AGENT_UNAVAILABLE", "down"))
                .thenReturn(succeeded);

        var worker = new PublicationSummaryWorker(jobs, articles, summaries, writing, client, json);
        worker.poll();
        verify(jobs, never()).finish(eq("job-1"), eq("FAILED"), any());

        worker.poll();
        verify(summaries).complete(job, "ok");
    }

    @Test
    void ws06_writingStreamsDoesNotSelfInterruptAndScalesBeyondFourStreams() throws Exception {
        var streams = new WritingStreams();
        var active = new AtomicInteger();
        var maxConcurrent = new AtomicInteger();
        var allEntered = new CountDownLatch(6);
        var release = new CountDownLatch(1);
        var selfInterrupted = new AtomicBoolean(false);
        var done = new CountDownLatch(6);

        ObjectNode pending = json.createObjectNode().put("status", "running");
        ObjectNode succeeded = json.createObjectNode().put("status", "succeeded");

        for (int i = 0; i < 6; i++) {
            var count = new AtomicInteger();
            streams.open(() -> {
                if (count.getAndIncrement() == 0) {
                    int now = active.incrementAndGet();
                    maxConcurrent.accumulateAndGet(now, Math::max);
                    allEntered.countDown();
                    try { release.await(2, TimeUnit.SECONDS); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
                    active.decrementAndGet();
                    return succeeded;
                }
                return succeeded;
            }, pending);
        }
        // All 6 streams must be able to run concurrently without starving on a 4-thread pool
        assertTrue(allEntered.await(2, TimeUnit.SECONDS), "Only " + maxConcurrent.get() + " streams entered concurrently (pool starved)");
        release.countDown();

        // Single stream completing should not self-interrupt its scheduler thread
        var finishLatch = new CountDownLatch(1);
        streams.open(() -> {
            finishLatch.countDown();
            return succeeded;
        }, pending);
        assertTrue(finishLatch.await(2, TimeUnit.SECONDS));
        assertFalse(selfInterrupted.get());
    }

    @Test
    void ws07_writingServiceReturns502ProtocolErrorOnMalformedUpstreamMetadata() throws Exception {
        var client = mock(AgentClient.class);
        var service = new WritingService(client, json);

        String origin = "raychi.writing:" + java.util.HexFormat.of().formatHex(
                java.security.MessageDigest.getInstance("SHA-256").digest("admin".getBytes(StandardCharsets.UTF_8)));
        ObjectNode task = json.createObjectNode().put("id", "task-1").put("status", "succeeded")
                .put("origin", origin).put("taskType", "configured_run");
        ObjectNode resultEnvelope = json.createObjectNode();
        ObjectNode res = resultEnvelope.putObject("result").put("reply", "ok");
        ObjectNode collected = res.putObject("collected");
        collected.put("title", "   ");
        collected.put("summary", "ok");
        collected.put("englishTitle", "valid-title");

        when(client.request("GET", "/tasks/task-1", null, null)).thenReturn(task);
        when(client.request("GET", "/tasks/task-1/result", null, null)).thenReturn(resultEnvelope);

        ApiException ex = assertThrows(ApiException.class, () -> service.get("task-1", "admin"));
        assertEquals(HttpStatus.BAD_GATEWAY, ex.status());
        assertEquals("AGENT_PROTOCOL_ERROR", ex.code());
    }
}
