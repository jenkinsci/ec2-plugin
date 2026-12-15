package hudson.plugins.ec2.ssh;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

import hudson.model.TaskListener;
import hudson.plugins.ec2.EC2Cloud;
import hudson.plugins.ec2.EC2Computer;
import hudson.plugins.ec2.SlaveTemplate;
import hudson.remoting.Channel;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.keyverifier.AcceptAllServerKeyVerifier;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.core.CoreModuleProperties;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.command.AbstractCommandSupport;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import org.mockito.ArgumentCaptor;

@WithJenkins
class RemotingStderrFlowControlTest {

    private static final int WINDOW_SIZE = 2 * 1024 * 1024;
    private static final int STDERR_SIZE = 3 * 1024 * 1024;
    private static final int REQUEST = 0x42;
    private static final int RESPONSE = 0x7e;
    private static final long TIMEOUT_MS = 15_000L;

    @Test
    void remotingStreamsRemainUsableAfterStderrExceedsChannelWindow(@TempDir Path tempDir) throws Exception {
        try (SshServer server = SshServer.setUpDefaultServer();
                SshClient client = SshClient.setUpDefaultClient()) {
            server.setHost("127.0.0.1");
            server.setPort(0);
            server.setKeyPairProvider(new SimpleGeneratorHostKeyProvider(tempDir.resolve("hostkey.ser")));
            server.setPasswordAuthenticator((username, password, session) -> "test".equals(password));
            server.setCommandFactory((channel, command) -> new StderrFloodCommand(command));
            server.start();

            // Trust only the ephemeral server used by this loopback test.
            client.setServerKeyVerifier(AcceptAllServerKeyVerifier.INSTANCE);
            CoreModuleProperties.WINDOW_SIZE.set(client, (long) WINDOW_SIZE);
            client.start();

            try (ClientSession session = client.connect("test", "127.0.0.1", server.getPort())
                            .verify(TIMEOUT_MS)
                            .getSession();
                    ByteArrayOutputStream log = new ByteArrayOutputStream();
                    PrintStream logger = new PrintStream(log, true, StandardCharsets.UTF_8)) {
                session.addPasswordIdentity("test");

                EC2Computer computer = mock(EC2Computer.class);
                when(computer.getCloud()).thenReturn(mock(EC2Cloud.class));
                SlaveTemplate template = mock(SlaveTemplate.class);
                EC2UnixLauncher launcher = spy(new EC2UnixLauncher());
                doReturn(session).when(launcher).connectToSsh(computer, TaskListener.NULL, template);

                launcher.launchRemotingAgent(computer, TaskListener.NULL, "stderr-flood", template, TIMEOUT_MS, logger);

                ArgumentCaptor<InputStream> stdout = ArgumentCaptor.forClass(InputStream.class);
                ArgumentCaptor<OutputStream> stdin = ArgumentCaptor.forClass(OutputStream.class);
                ArgumentCaptor<Channel.Listener> listener = ArgumentCaptor.forClass(Channel.Listener.class);
                verify(computer).setChannel(stdout.capture(), stdin.capture(), same(logger), listener.capture());

                // The server sends 3 MiB on stderr before it responds on stdout.
                // Without stderr consumption, the shared 2 MiB receive window stalls the command.
                FutureTask<Integer> roundTrip = new FutureTask<>(() -> {
                    stdin.getValue().write(REQUEST);
                    stdin.getValue().flush();
                    return stdout.getValue().read();
                });
                Thread reader = new Thread(roundTrip, "remoting-stderr-test");
                reader.setDaemon(true);
                reader.start();
                try {
                    assertEquals(
                            RESPONSE,
                            roundTrip.get(TIMEOUT_MS, TimeUnit.MILLISECONDS).intValue());
                    assertEquals(STDERR_SIZE, log.size(), "All stderr bytes must reach the agent log");
                } finally {
                    roundTrip.cancel(true);
                    listener.getValue().onClosed(null, null);
                }
            }
        }
    }

    private static class StderrFloodCommand extends AbstractCommandSupport {

        StderrFloodCommand(String command) {
            super(command, null);
        }

        @Override
        public void run() {
            try {
                byte[] chunk = new byte[8192];
                for (int sent = 0; sent < STDERR_SIZE; sent += chunk.length) {
                    getErrorStream().write(chunk);
                }
                getErrorStream().flush();

                if (getInputStream().read() != REQUEST) {
                    onExit(1, "Unexpected request");
                    return;
                }
                getOutputStream().write(RESPONSE);
                getOutputStream().flush();
                onExit(0);
            } catch (IOException e) {
                onExit(1, e.toString());
            }
        }
    }
}
