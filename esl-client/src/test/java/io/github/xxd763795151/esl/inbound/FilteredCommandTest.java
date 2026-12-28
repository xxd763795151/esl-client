package io.github.xxd763795151.esl.inbound;

import io.github.xxd763795151.esl.command.Execute;
import io.github.xxd763795151.esl.command.ExecuteResult;
import io.github.xxd763795151.esl.exception.CommandFailedException;
import io.github.xxd763795151.esl.test.FakeFreeSwitch;
import io.github.xxd763795151.esl.test.FakePeer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class FilteredCommandTest {

    private final FakeFreeSwitch fs = FakeFreeSwitch.start();
    private final InboundClient.Builder builder = InboundClient.builder().address("127.0.0.1", fs.port());
    private InboundClient client;

    private FakePeer connect() throws Exception {
        client = builder.build();
        client.connect().get(5, TimeUnit.SECONDS);
        return fs.awaitPeer(Duration.ofSeconds(5));
    }

    @AfterEach
    void close() {
        if (client != null) {
            client.close();
        }
        fs.close();
    }

    @Test
    void rejectsBlockedCommandsBeforeSendingAndRecoversAfterFilterRemoval() throws Exception {
        builder.events("ALL").filter("Event-Name", "CHANNEL_ANSWER");
        FakePeer peer = connect();
        assertBlocked(client.channel("call").playback("a.wav"), "CHANNEL_EXECUTE_COMPLETE");
        assertBlocked(client.bgapi("originate", "user/1000 &park"), "BACKGROUND_JOB");
        assertThat(peer.receivedLines()).containsExactly(
                "auth ClueCon", "event plain ALL", "filter Event-Name CHANNEL_ANSWER");

        // Fire-and-forget only depends on the command reply.
        client.channel("call").execute(Execute.builder("answer").fireAndForget().build()).get(5, TimeUnit.SECONDS);
        client.removeFilter("event-name", "CHANNEL_ANSWER").get(5, TimeUnit.SECONDS);
        assertThat(client.channel("call").answer().get(5, TimeUnit.SECONDS).completed()).isTrue();
        assertThat(client.bgapi("status").get(5, TimeUnit.SECONDS).isOk()).isTrue();
    }

    @Test
    void allowsMatchingChannelsAndCombinesPositiveFiltersButHonorsExclusions() throws Exception {
        builder.filter("Unique-ID", "call");
        FakePeer peer = connect();
        assertThat(client.channel("call").answer().get(5, TimeUnit.SECONDS).completed()).isTrue();
        assertBlocked(client.channel("other").answer(), "CHANNEL_EXECUTE_COMPLETE");
        assertBlocked(client.bgapi("status"), "BACKGROUND_JOB");
        client.addFilter("Event-Name", "+BACKGROUND_JOB").get(5, TimeUnit.SECONDS);
        assertThat(client.bgapi("status").get(5, TimeUnit.SECONDS).isOk()).isTrue();
        client.addFilter("Event-Name", "-CHANNEL_EXECUTE_COMPLETE").get(5, TimeUnit.SECONDS);
        assertBlocked(client.channel("call").answer(), "CHANNEL_EXECUTE_COMPLETE");
        assertThat(peer.receivedLines()).doesNotContain("sendmsg other").containsOnlyOnce("sendmsg call");
    }

    @Test
    void onlyAllowingExecutionCompletionsStillLetsPlaybackFinish() throws Exception {
        builder.filter("Event-Name", "CHANNEL_EXECUTE_COMPLETE");
        connect();
        assertThat(client.channel("call").playback("a.wav").get(5, TimeUnit.SECONDS).completed()).isTrue();
    }

    @Test
    void changingFiltersDoesNotReportAnAcceptedCommandAsRejected() throws Exception {
        FakePeer peer = connect().autoCompleteExecute(false);
        peer.handler((socket, command) -> {
            if (command.line().equals("filter Event-Name BAD")) {
                socket.reply("-ERR invalid filter");
                return true;
            }
            return false;
        });
        CompletableFuture<ExecuteResult> playing = client.channel("call").playback("menu.wav");
        var sent = peer.awaitCommand(cmd -> cmd.is("sendmsg"), Duration.ofSeconds(5));
        assertThatThrownBy(() -> client.addFilter("Event-Name", "BAD").get(5, TimeUnit.SECONDS))
                .hasCauseInstanceOf(CommandFailedException.class);
        assertThat(playing).isNotDone();
        peer.autoCompleteExecute(true);
        assertThat(client.channel("second").answer().get(5, TimeUnit.SECONDS).completed()).isTrue();
        client.addFilter("Event-Name", "CHANNEL_ANSWER").get(5, TimeUnit.SECONDS);
        assertThat(playing).isNotDone();
        client.removeAllFilters().get(5, TimeUnit.SECONDS);
        peer.completeExecute(sent);
        assertThat(playing.get(5, TimeUnit.SECONDS).completed()).isTrue();
    }

    private static void assertBlocked(CompletableFuture<?> result, String event) {
        assertThatThrownBy(() -> result.get(5, TimeUnit.SECONDS))
                .hasCauseInstanceOf(CommandFailedException.class)
                .hasMessageContaining("filter").hasMessageContaining(event);
    }
}
