package io.github.xxd763795151.esl.inbound;

import io.github.xxd763795151.esl.app.CallChannel;
import io.github.xxd763795151.esl.app.PlayAndGetDigits;
import io.github.xxd763795151.esl.command.ApiResponse;
import io.github.xxd763795151.esl.exception.CommandFailedException;
import io.github.xxd763795151.esl.test.FakeFreeSwitch;
import io.github.xxd763795151.esl.test.FakePeer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class CallChannelTest {

    private final FakeFreeSwitch fs = FakeFreeSwitch.start();
    private final InboundClient client = InboundClient.builder().address("127.0.0.1", fs.port()).build();
    private final CallChannel call = client.channel("call-1");
    private FakePeer peer;

    @BeforeEach
    void connect() throws Exception {
        client.connect().get(5, TimeUnit.SECONDS);
        peer = fs.awaitPeer(Duration.ofSeconds(5));
    }

    @AfterEach
    void close() {
        client.close();
        fs.close();
    }

    @Test
    void apiPreservesRejectionsSentAsCommandReplies() throws Exception {
        peer.handler((socket, command) -> {
            if (!command.is("api")) {
                return false;
            }
            socket.reply("-ERR permission denied");
            return true;
        });

        ApiResponse denied = client.api("status").get(5, TimeUnit.SECONDS);
        assertThat(denied.isOk()).isFalse();
        assertThat(denied.body()).isEqualTo("-ERR permission denied");
        assertThatThrownBy(() -> call.kill(null).get(5, TimeUnit.SECONDS))
                .hasCauseInstanceOf(CommandFailedException.class)
                .hasMessageContaining("-ERR permission denied");
        assertThatThrownBy(() -> call.exists().get(5, TimeUnit.SECONDS))
                .hasCauseInstanceOf(CommandFailedException.class);
    }

    @Test
    void apiKeepsNormalResponseBodiesAndErrors() throws Exception {
        peer.handler((socket, command) -> {
            if (command.line().equals("api uuid_exists call-1")) {
                socket.apiResponse("false\n");
                return true;
            }
            return false;
        });
        assertThat(call.kill(null).get(5, TimeUnit.SECONDS).body()).isEqualTo("+OK\n");
        assertThat(call.exists().get(5, TimeUnit.SECONDS)).isFalse();
        ApiResponse error = client.api("echo", "-ERR failed").get(5, TimeUnit.SECONDS);
        assertThat(error.body()).isEqualTo("-ERR failed");
        assertThat(error.isOk()).isFalse();
    }

    @ParameterizedTest
    @CsvSource({
            "failure, 12,",
            "failure, 1234,",
            ", 12,",
            "timeout, 0012, 0012",
            "success, 12345, 12345"
    })
    void validatesCollectedDigits(String readResult, String digits, String expected) throws Exception {
        if (readResult != null) {
            peer.executeVariable("read_result", readResult);
        }
        peer.executeVariable(PlayAndGetDigits.DEFAULT_VARIABLE, digits);
        PlayAndGetDigits options = PlayAndGetDigits.builder("menu.wav").digits(4, 5).tries(1).build();

        assertThat(call.playAndGetDigits(options).get(5, TimeUnit.SECONDS)).isEqualTo(expected);
        assertThat(call.read(4, 5, "menu.wav", Duration.ofSeconds(2), "#").get(5, TimeUnit.SECONDS))
                .isEqualTo(expected);
    }
}
