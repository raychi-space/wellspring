package space.raychi.wellspring.ai;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import space.raychi.wellspring.api.ApiException;
import space.raychi.wellspring.service.AdminAccountService;

class AiInnerQualityTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void ws06_writingStreamsDoesNotSelfInterruptAndScalesBeyondFourStreams() throws Exception {
        var streams = new WritingStreams();
        try {
            var active = new AtomicInteger();
            var maxConcurrent = new AtomicInteger();
            var allEntered = new CountDownLatch(6);
            var release = new CountDownLatch(1);
            var selfInterrupted = new AtomicBoolean(false);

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
            assertTrue(allEntered.await(2, TimeUnit.SECONDS), "Only " + maxConcurrent.get() + " streams entered concurrently");
            release.countDown();

            var finishLatch = new CountDownLatch(1);
            var nextTickObservedClean = new CountDownLatch(1);
            streams.open(() -> {
                finishLatch.countDown();
                return succeeded;
            }, pending);
            assertTrue(finishLatch.await(2, TimeUnit.SECONDS));
            Thread.sleep(200);
            streams.open(() -> {
                if (Thread.currentThread().isInterrupted()) selfInterrupted.set(true);
                nextTickObservedClean.countDown();
                return succeeded;
            }, pending);
            assertTrue(nextTickObservedClean.await(2, TimeUnit.SECONDS));
            assertFalse(selfInterrupted.get(), "Scheduler thread was self-interrupted");
        } finally {
            streams.stop();
        }
    }

    @Test
    void ws07_agentControllerEventsReturnsProper401MessageForNonAdminPrincipal() {
        var controller = new AgentController(
                mock(AgentClient.class), mock(WritingService.class), mock(WritingStreams.class),
                mock(AdminAccountService.class));
        ApiException ex = assertThrows(ApiException.class, () -> controller.events(
                "task-1", () -> "plain-user",
                mock(jakarta.servlet.http.HttpServletRequest.class),
                mock(jakarta.servlet.http.HttpServletResponse.class)));
        assertEquals(HttpStatus.UNAUTHORIZED, ex.status());
        assertEquals("AUTH_REQUIRED", ex.code());
        assertEquals("请先登录。", ex.getMessage());
    }
}
