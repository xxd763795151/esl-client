package io.github.xxd763795151.esl.internal.netty;

import io.github.xxd763795151.esl.command.EslCommand;
import io.github.xxd763795151.esl.command.Execute;
import io.github.xxd763795151.esl.event.EslEvent;
import io.github.xxd763795151.esl.exception.CommandTimeoutException;
import io.github.xxd763795151.esl.internal.ConnectionSettings;
import io.github.xxd763795151.esl.internal.SessionState;
import io.github.xxd763795151.esl.metrics.EslMetrics;
import io.github.xxd763795151.esl.protocol.ContentTypes;
import io.github.xxd763795151.esl.protocol.EslHeaders;
import io.github.xxd763795151.esl.protocol.EslMessage;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FilteredEventTimeoutTest {

    private final EmbeddedChannel channel = new EmbeddedChannel();
    private final SessionState state = new SessionState();

    private ChannelConnection connection(Duration executeTimeout) {
        channel.freezeTime();
        var settings = new ConnectionSettings(Duration.ofSeconds(30), Duration.ZERO, executeTimeout,
                Duration.ZERO, EslCommand.api("version"), 1024, 1024);
        return new ChannelConnection(channel, settings, state, Runnable::run, EslMetrics.NOOP,
                new ChannelConnection.Callbacks() {
                    @Override
                    public void onEvent(ChannelConnection connection, EslEvent event) {
                    }

                    @Override
                    public void onClosed(ChannelConnection connection, Throwable cause) {
                    }
                });
    }

    private void acknowledge() {
        channel.writeInbound(new EslMessage(EslHeaders.of(Map.of(
                "Content-Type", ContentTypes.COMMAND_REPLY, "Reply-Text", "+OK")), ""));
    }

    private void advanceMinutes(int minutes) {
        channel.advanceTimeBy(minutes, TimeUnit.MINUTES);
        channel.runScheduledPendingTasks();
    }

    private static void assertTimedOut(CompletableFuture<?> future) {
        assertThat(future).isCompletedExceptionally();
        assertThatThrownBy(future::join).hasCauseInstanceOf(CommandTimeoutException.class);
    }

    @AfterEach
    void close() {
        channel.finishAndReleaseAll();
    }

    @Test
    void aFilterAddedDuringAnUnlimitedWaitBoundsPendingJobsAndExecutions() {
        var conn = connection(Duration.ZERO);
        var execute = conn.execute("call", Execute.of("park", null));
        acknowledge();
        var job = conn.bgapi(EslCommand.bgapi("originate", "user/1000 &park"));
        acknowledge();
        advanceMinutes(10);
        assertThat(execute).isNotDone();
        assertThat(job).isNotDone();

        conn.send(new EslCommand.Filter("Event-Name", "CHANNEL_ANSWER"), Function.identity());
        acknowledge();
        advanceMinutes(4);
        assertThat(execute).isNotDone();
        assertThat(job).isNotDone();
        advanceMinutes(1);
        assertTimedOut(execute);
        assertTimedOut(job);
        assertThat(conn.pendingExecutes()).isZero();
        assertThat(conn.pendingJobs()).isZero();
    }

    @Test
    void serverSideRegexGetsAFallbackButMatchingChannelFiltersAllowLongCalls() {
        var conn = connection(Duration.ZERO);
        state.record(new EslCommand.Filter("Unique-ID", "call"));
        state.record(new EslCommand.Filter("Event-Name", "/^CHANNEL_ANSWER$/"));
        var matching = conn.execute("call", Execute.of("conference", "room"));
        acknowledge();
        var uncertain = conn.execute("other", Execute.of("answer", null));
        acknowledge();
        advanceMinutes(5);
        assertTimedOut(uncertain);
        assertThat(matching).isNotDone();
        assertThat(conn.pendingExecutes()).isOne();
    }

    @Test
    void explicitTimeoutTakesPrecedenceOverFallback() {
        var conn = connection(Duration.ofMinutes(7));
        state.record(new EslCommand.Filter("Caller-Caller-ID-Number", "1234"));
        var execute = conn.execute("call", Execute.of("park", null));
        acknowledge();
        advanceMinutes(6);
        assertThat(execute).isNotDone();
        advanceMinutes(1);
        assertTimedOut(execute);
    }
}
