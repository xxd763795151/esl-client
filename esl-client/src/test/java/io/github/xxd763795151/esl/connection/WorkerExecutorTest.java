package io.github.xxd763795151.esl.connection;

import io.github.xxd763795151.esl.exception.CommandTimeoutException;
import io.github.xxd763795151.esl.inbound.InboundClient;
import io.github.xxd763795151.esl.internal.EslFuture;
import io.github.xxd763795151.esl.internal.Futures;
import io.github.xxd763795151.esl.outbound.OutboundServer;
import io.github.xxd763795151.esl.test.FakeFreeSwitch;
import io.github.xxd763795151.esl.test.FakePeer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WorkerExecutorTest {

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final CompletableFuture<Thread> finished = new CompletableFuture<>();

    @AfterEach
    void stopWorker() {
        worker.shutdownNow();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void completionPoolSaturationNeverRunsTheCallbackOnNetty(boolean reject) throws Exception {
        try (EslResources resources = EslResources.builder().workerExecutor(worker).completionExecutor(task -> {
            if (reject) {
                throw new RejectedExecutionException();
            }
            task.run();
        }).build()) {
            var source = new CompletableFuture<String>();
            var callback = Futures.relay(source, value -> EslFuture.isIoThread(), resources.completions());
            resources.ioGroup().execute(() -> source.complete("ready"));
            assertThat(callback.get(5, TimeUnit.SECONDS)).isFalse();
        }
    }

    @Test
    void outboundScriptCanWaitForExecutionOnTheOnlyWorker() throws Exception {
        try (EslResources resources = EslResources.builder().workerExecutor(worker).build();
             FakeFreeSwitch fs = FakeFreeSwitch.dialer();
             OutboundServer server = OutboundServer.builder().resources(resources).host("127.0.0.1").port(0)
                     .shutdownTimeout(Duration.ofSeconds(2))
                     .handler(session -> runScript(() -> {
                         var answer = session.channel().answer().orTimeout(3, TimeUnit.SECONDS).join();
                         assertThat(answer.event().uniqueId()).isEqualTo("call-1");
                     })).build()) {
            server.start().get(5, TimeUnit.SECONDS);
            FakePeer peer = fs.dialOutbound(server.localAddress().getPort(), Map.of("Unique-ID", "call-1"));
            assertFinishedOnWorker();
            peer.close();
        }
        assertThat(worker.isShutdown()).isFalse();
    }

    @Test
    void inboundListenerCanWaitForAReplyAndAnExecutionTimeoutOnTheOnlyWorker() throws Exception {
        try (EslResources resources = EslResources.builder().workerExecutor(worker).build();
             FakeFreeSwitch fs = FakeFreeSwitch.start();
             InboundClient client = InboundClient.builder().resources(resources).address("127.0.0.1", fs.port())
                     .events("CHANNEL_ANSWER").executeTimeout(Duration.ofMillis(250)).build()) {
            client.addEventListener(event -> runScript(() -> {
                var echo = client.api("echo", event.uniqueId()).orTimeout(3, TimeUnit.SECONDS).join();
                assertThat(echo.body()).isEqualTo("call-2");
                assertThatThrownBy(() -> client.channel(event.uniqueId()).playback("menu.wav")
                        .orTimeout(3, TimeUnit.SECONDS).join()).hasCauseInstanceOf(CommandTimeoutException.class);
            }));
            client.connect().get(5, TimeUnit.SECONDS);
            FakePeer peer = fs.awaitPeer(Duration.ofSeconds(5)).autoCompleteExecute(false);
            peer.event("CHANNEL_ANSWER", "call-2", Map.of());
            assertFinishedOnWorker();
        }
        assertThat(worker.isShutdown()).isFalse();
    }

    // Propagate callback failures to JUnit. Bound each join independently so a regression frees the worker.
    private void runScript(Runnable script) {
        try {
            script.run();
            finished.complete(Thread.currentThread());
        } catch (Throwable error) {
            finished.completeExceptionally(error);
        }
    }

    private void assertFinishedOnWorker() throws Exception {
        Thread actual = finished.get(5, TimeUnit.SECONDS);
        assertThat(actual).isSameAs(worker.submit(Thread::currentThread).get(5, TimeUnit.SECONDS));
    }
}
