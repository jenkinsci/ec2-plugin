package hudson.plugins.ec2;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.*;

import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.model.Executor;
import hudson.model.Label;
import hudson.model.Node;
import hudson.model.Queue;
import hudson.model.Queue.Executable;
import hudson.model.Queue.Task;
import hudson.model.ResourceList;
import hudson.model.queue.CauseOfBlockage;
import hudson.plugins.ec2.util.AmazonEC2FactoryMockImpl;
import hudson.plugins.ec2.util.MinimumInstanceChecker;
import hudson.plugins.ec2.util.MinimumNumberOfInstancesTimeRangeConfig;
import hudson.plugins.ec2.util.PrivateKeyHelper;
import hudson.plugins.ec2.util.SSHCredentialHelper;
import hudson.security.ACL;
import hudson.security.AccessControlled;
import hudson.security.Permission;
import hudson.slaves.OfflineCause;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.Month;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.stream.Collectors;
import jenkins.model.Jenkins;
import jenkins.util.NonLocalizable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.Issue;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.LogRecorder;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import org.springframework.security.core.Authentication;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.ec2.model.InstanceType;

@WithJenkins
class EC2RetentionStrategyTest {

    private final AtomicBoolean idleTimeoutCalled = new AtomicBoolean(false);
    private final AtomicBoolean graceTimeoutCalled = new AtomicBoolean(false);
    private final AtomicBoolean launchTimeoutCalled = new AtomicBoolean(false);
    private final AtomicBoolean terminateCalled = new AtomicBoolean(false);
    private static final ZoneId zoneId = ZoneId.systemDefault();

    private JenkinsRule r;
    private final LogRecorder logging = new LogRecorder();
    private ExecutorService originalExecutor;

    private static class DirectExecutorService extends AbstractExecutorService {
        @Override
        public void execute(Runnable command) {
            command.run();
        }

        @Override
        public void shutdown() {}

        @Override
        public List<Runnable> shutdownNow() {
            return List.of();
        }

        @Override
        public boolean isShutdown() {
            return false;
        }

        @Override
        public boolean isTerminated() {
            return false;
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) {
            return true;
        }
    }

    @BeforeEach
    void setUp(JenkinsRule rule) {
        r = rule;
        originalExecutor = EC2RetentionStrategy.HEAVY_WORK_EXECUTOR;
        EC2RetentionStrategy.HEAVY_WORK_EXECUTOR = new DirectExecutorService();
    }

    @org.junit.jupiter.api.AfterEach
    void tearDown() {
        EC2RetentionStrategy.HEAVY_WORK_EXECUTOR = originalExecutor;
        MinimumInstanceChecker.clock = Clock.systemDefaultZone();
    }

    @Test
    void testOnBillingHourRetention() throws Exception {
        List<int[]> upTime = new ArrayList<>();
        List<Boolean> expected = new ArrayList<>();
        upTime.add(new int[] {58, 0});
        expected.add(true);
        upTime.add(new int[] {57, 59});
        expected.add(false);
        upTime.add(new int[] {59, 0});
        expected.add(true);
        upTime.add(new int[] {59, 30});
        expected.add(true);
        upTime.add(new int[] {60, 0});
        expected.add(false);

        for (int i = 0; i < upTime.size(); i++) {
            int[] t = upTime.get(i);
            EC2Computer computer = computerWithUpTime(t[0], t[1]);
            EC2RetentionStrategy rs = new EC2RetentionStrategy("-2");
            checkRetentionStrategy(rs, computer);
            assertEquals(
                    expected.get(i),
                    idleTimeoutCalled.get(),
                    "Expected " + t[0] + "m" + t[1] + "s to be " + expected.get(i));
            // reset the assumption
            idleTimeoutCalled.set(false);
        }
    }

    @Test
    void testRetentionWhenQueueHasWaitingItemForThisNode() throws Exception {
        EC2RetentionStrategy rs = new EC2RetentionStrategy("-2");
        EC2Computer computer = computerWithIdleTime(59, 0);
        final Label selfLabel = computer.getNode().getSelfLabel();
        final Queue queue = Jenkins.get().getQueue();
        final Task task = taskForLabel(selfLabel, false);
        queue.schedule(task, 500);
        checkRetentionStrategy(rs, computer);
        assertFalse(idleTimeoutCalled.get(), "Expected computer to be left running");
        queue.cancel(task);
        EC2RetentionStrategy rs2 = new EC2RetentionStrategy("-2");
        checkRetentionStrategy(rs2, computer);
        assertTrue(idleTimeoutCalled.get(), "Expected computer to be idled");
    }

    @Test
    void testRetentionWhenQueueHasBlockedItemForThisNode() throws Exception {
        EC2RetentionStrategy rs = new EC2RetentionStrategy("-2");
        EC2Computer computer = computerWithIdleTime(59, 0);
        final Label selfLabel = computer.getNode().getSelfLabel();
        final Queue queue = Jenkins.get().getQueue();
        final Task task = taskForLabel(selfLabel, true);
        queue.schedule(task, 0);
        checkRetentionStrategy(rs, computer);
        assertFalse(idleTimeoutCalled.get(), "Expected computer to be left running");
        queue.cancel(task);
        EC2RetentionStrategy rs2 = new EC2RetentionStrategy("-2");
        checkRetentionStrategy(rs2, computer);
        assertTrue(idleTimeoutCalled.get(), "Expected computer to be idled");
    }

    private interface AccessControlledTask extends Queue.Task, AccessControlled {}

    private Queue.Task taskForLabel(final Label label, boolean blocked) {
        final CauseOfBlockage cob = blocked
                ? new CauseOfBlockage() {
                    @Override
                    public String getShortDescription() {
                        return "Blocked";
                    }
                }
                : null;
        return new AccessControlledTask() {
            @Override
            @NonNull
            public ACL getACL() {
                return new ACL() {
                    @Override
                    public boolean hasPermission2(@NonNull Authentication a, @NonNull Permission permission) {
                        return true;
                    }
                };
            }

            @Override
            public ResourceList getResourceList() {
                return null;
            }

            @Override
            public Node getLastBuiltOn() {
                return null;
            }

            @Override
            public long getEstimatedDuration() {
                return -1;
            }

            @Override
            public Label getAssignedLabel() {
                return label;
            }

            @Override
            public Executable createExecutable() {
                return null;
            }

            @Override
            public String getDisplayName() {
                return null;
            }

            @Override
            public CauseOfBlockage getCauseOfBlockage() {
                return cob;
            }

            @Override
            public boolean hasAbortPermission() {
                return false;
            }

            @Override
            public String getUrl() {
                return null;
            }

            @Override
            public String getName() {
                return null;
            }

            @Override
            public String getFullDisplayName() {
                return null;
            }

            @Override
            public void checkAbortPermission() {}
        };
    }

    private EC2Computer computerWithIdleTime(final int minutes, final int seconds) throws Exception {
        return computerWithIdleTime(minutes, seconds, false, null);
    }

    /*
     * Creates a computer with the params passed. If isOnline is null, the computer returns the real value, otherwise,
     * the computer returns the value established.
     */
    private EC2Computer computerWithIdleTime(
            final int minutes, final int seconds, final Boolean isOffline, final Boolean isConnecting)
            throws Exception {
        final EC2AbstractSlave slave =
                new EC2AbstractSlave(
                        "name",
                        "id",
                        "description",
                        "fs",
                        1,
                        null,
                        "label",
                        null,
                        null,
                        "init",
                        "tmpDir",
                        new ArrayList<>(),
                        "remote",
                        EC2AbstractSlave.DEFAULT_JAVA_PATH,
                        "jvm",
                        false,
                        "idle",
                        null,
                        "cloud",
                        Integer.MAX_VALUE,
                        null,
                        ConnectionStrategy.PRIVATE_IP,
                        -1,
                        Tenancy.Default,
                        EC2AbstractSlave.DEFAULT_METADATA_ENDPOINT_ENABLED,
                        EC2AbstractSlave.DEFAULT_METADATA_TOKENS_REQUIRED,
                        EC2AbstractSlave.DEFAULT_METADATA_HOPS_LIMIT,
                        EC2AbstractSlave.DEFAULT_METADATA_SUPPORTED,
                        EC2AbstractSlave.DEFAULT_ENCLAVE_ENABLED) {
                    @Override
                    public Future<?> terminate() {
                        return CompletableFuture.completedFuture(null);
                    }

                    @Override
                    public String getEc2Type() {
                        return null;
                    }

                    @Override
                    void idleTimeout() {
                        idleTimeoutCalled.set(true);
                    }
                };
        EC2Computer computer = new EC2Computer(slave) {

            private final Instant launchedAt = Instant.now().minus(Duration.ofSeconds(minutes * 60L + seconds));

            @Override
            public EC2AbstractSlave getNode() {
                return slave;
            }

            @Override
            public long getUptime() throws SdkException {
                return ((minutes * 60L) + seconds) * 1000L;
            }

            @Override
            public Instant getLaunchTime() {
                return this.launchedAt;
            }

            @Override
            public boolean isOffline() {
                return isOffline == null ? super.isOffline() : isOffline;
            }

            @Override
            public InstanceState getState() {
                return InstanceState.RUNNING;
            }

            @Override
            public SlaveTemplate getSlaveTemplate() {
                return new SlaveTemplate(
                        "ami-123",
                        EC2AbstractSlave.TEST_ZONE,
                        null,
                        "default",
                        "foo",
                        InstanceType.M1_LARGE.toString(),
                        false,
                        "ttt",
                        Node.Mode.NORMAL,
                        "AMI description",
                        "bar",
                        "bbb",
                        "aaa",
                        "10",
                        "fff",
                        null,
                        EC2AbstractSlave.DEFAULT_JAVA_PATH,
                        "-Xmx1g",
                        false,
                        "subnet-123 subnet-456",
                        null,
                        null,
                        0,
                        0,
                        null,
                        "",
                        false,
                        false,
                        "",
                        false,
                        "",
                        false,
                        false,
                        false,
                        ConnectionStrategy.PRIVATE_DNS,
                        -1,
                        Collections.emptyList(),
                        null,
                        Tenancy.Default,
                        EbsEncryptRootVolume.DEFAULT,
                        EC2AbstractSlave.DEFAULT_METADATA_ENDPOINT_ENABLED,
                        EC2AbstractSlave.DEFAULT_METADATA_TOKENS_REQUIRED,
                        EC2AbstractSlave.DEFAULT_METADATA_HOPS_LIMIT,
                        EC2AbstractSlave.DEFAULT_METADATA_SUPPORTED,
                        EC2AbstractSlave.DEFAULT_ENCLAVE_ENABLED);
            }

            @Override
            public boolean isConnecting() {
                return isConnecting == null ? super.isConnecting() : isConnecting;
            }
        };
        assertTrue(computer.isIdle());
        assertTrue(isOffline == null || computer.isOffline() == isOffline);
        return computer;
    }

    private EC2Computer computerWithUpTime(final int minutes, final int seconds) throws Exception {
        return computerWithUpTime(minutes, seconds, false, null);
    }

    /*
     * Creates a computer with the params passed. If isOnline is null, the computer returns the real value, otherwise,
     * the computer returns the value established.
     */
    private EC2Computer computerWithUpTime(
            final int minutes, final int seconds, final Boolean isOffline, final Boolean isConnecting)
            throws Exception {
        return computerWithUpTime(minutes, seconds, isOffline, isConnecting, 0L);
    }

    /*
     * As above, but additionally fixes the epoch-millis at which the agent came online. Pass 0 to model
     * an agent that has never connected.
     */
    private EC2Computer computerWithUpTime(
            final int minutes,
            final int seconds,
            final Boolean isOffline,
            final Boolean isConnecting,
            final long onlineSinceMillis)
            throws Exception {
        return computerWithUpTime(
                minutes, seconds, isOffline, isConnecting, onlineSinceMillis, 0L, Integer.MAX_VALUE, null);
    }

    /*
     * As above, but additionally fixes the epoch-millis at which provisioning was requested, the node's
     * launch timeout in seconds, and the template the computer reports. Pass 0 for
     * provisionRequestedAtMillis to model a node whose timestamp was lost, and null for the template to
     * get the default one.
     */
    private EC2Computer computerWithUpTime(
            final int minutes,
            final int seconds,
            final Boolean isOffline,
            final Boolean isConnecting,
            final long onlineSinceMillis,
            final long provisionRequestedAtMillis,
            final int launchTimeoutSeconds,
            final SlaveTemplate slaveTemplate)
            throws Exception {
        idleTimeoutCalled.set(false);
        graceTimeoutCalled.set(false);
        launchTimeoutCalled.set(false);
        final EC2AbstractSlave slave =
                new EC2AbstractSlave(
                        "name",
                        "id",
                        "description",
                        "fs",
                        1,
                        null,
                        "label",
                        null,
                        null,
                        "init",
                        "tmpDir",
                        new ArrayList<>(),
                        "remote",
                        EC2AbstractSlave.DEFAULT_JAVA_PATH,
                        "jvm",
                        false,
                        "idle",
                        null,
                        "cloud",
                        launchTimeoutSeconds,
                        null,
                        ConnectionStrategy.PRIVATE_IP,
                        -1,
                        Tenancy.Default,
                        EC2AbstractSlave.DEFAULT_METADATA_ENDPOINT_ENABLED,
                        EC2AbstractSlave.DEFAULT_METADATA_TOKENS_REQUIRED,
                        EC2AbstractSlave.DEFAULT_METADATA_HOPS_LIMIT,
                        EC2AbstractSlave.DEFAULT_METADATA_SUPPORTED,
                        EC2AbstractSlave.DEFAULT_ENCLAVE_ENABLED) {
                    @Override
                    public Future<?> terminate() {
                        return CompletableFuture.completedFuture(null);
                    }

                    @Override
                    public String getEc2Type() {
                        return null;
                    }

                    @Override
                    void idleTimeout() {
                        idleTimeoutCalled.set(true);
                    }

                    @Override
                    void graceTimeout() {
                        graceTimeoutCalled.set(true);
                    }

                    @Override
                    void launchTimeout() {
                        launchTimeoutCalled.set(true);
                    }
                };
        EC2Computer computer = new EC2Computer(slave) {
            private final Instant launchedAt = Instant.now().minus(Duration.ofSeconds(minutes * 60L + seconds));

            @Override
            public EC2AbstractSlave getNode() {
                return slave;
            }

            @Override
            public long getUptime() throws SdkException {
                return ((minutes * 60L) + seconds) * 1000L;
            }

            @Override
            public Instant getLaunchTime() {
                return this.launchedAt;
            }

            @Override
            public long getOnlineSinceMillis() {
                return onlineSinceMillis;
            }

            @Override
            public long getProvisionRequestedAtMillis() {
                return provisionRequestedAtMillis == 0
                        ? super.getProvisionRequestedAtMillis()
                        : provisionRequestedAtMillis;
            }

            @Override
            public boolean isOffline() {
                return isOffline == null ? super.isOffline() : isOffline;
            }

            @Override
            public InstanceState getState() {
                return InstanceState.RUNNING;
            }

            @Override
            public SlaveTemplate getSlaveTemplate() {
                return slaveTemplate == null ? templateWithIdleTermination(null) : slaveTemplate;
            }

            @Override
            public boolean isConnecting() {
                return isConnecting == null ? super.isConnecting() : isConnecting;
            }
        };
        assertTrue(computer.isIdle());
        assertTrue(isOffline == null || computer.isOffline() == isOffline);
        return computer;
    }

    /*
     * The template the mock computers report. Pass null for idleTerminationMinutes to leave it unset,
     * as a template saved without an explicit idle termination time would be.
     */
    private static SlaveTemplate templateWithIdleTermination(String idleTerminationMinutes) {
        return templateWithIdleTermination(idleTerminationMinutes, "ttt");
    }

    private static SlaveTemplate templateWithIdleTermination(String idleTerminationMinutes, String labels) {
        return new SlaveTemplate(
                "ami-123",
                EC2AbstractSlave.TEST_ZONE,
                null,
                "default",
                "foo",
                InstanceType.M1_LARGE.toString(),
                false,
                labels,
                Node.Mode.NORMAL,
                "AMI description",
                "bar",
                "bbb",
                "aaa",
                "10",
                "fff",
                null,
                EC2AbstractSlave.DEFAULT_JAVA_PATH,
                "-Xmx1g",
                false,
                "subnet-123 subnet-456",
                null,
                idleTerminationMinutes,
                0,
                0,
                null,
                "",
                false,
                false,
                "",
                false,
                "",
                false,
                false,
                false,
                ConnectionStrategy.PRIVATE_DNS,
                -1,
                Collections.emptyList(),
                null,
                Tenancy.Default,
                EbsEncryptRootVolume.DEFAULT,
                EC2AbstractSlave.DEFAULT_METADATA_ENDPOINT_ENABLED,
                EC2AbstractSlave.DEFAULT_METADATA_TOKENS_REQUIRED,
                EC2AbstractSlave.DEFAULT_METADATA_HOPS_LIMIT,
                EC2AbstractSlave.DEFAULT_METADATA_SUPPORTED,
                EC2AbstractSlave.DEFAULT_ENCLAVE_ENABLED);
    }

    private static SlaveTemplate templateWithGracePeriod(int gracePeriodMinutes, boolean discardAfterGracePeriod) {
        SlaveTemplate template = templateWithIdleTermination(null);
        template.setGracePeriodMinutes(gracePeriodMinutes);
        template.setDiscardAfterGracePeriod(discardAfterGracePeriod);
        return template;
    }

    @Test
    void testOnUsageCountRetention() throws Exception {
        EC2RetentionStrategy rs = new EC2RetentionStrategy("0");
        List<Integer> usageCounts = new ArrayList<>();
        List<Boolean> expected = new ArrayList<>();
        usageCounts.add(5);
        expected.add(false);

        for (int i = 0; i < usageCounts.size(); i++) {
            int usageCount = usageCounts.get(i);
            // We test usageCount down to -1 which is unlimited agent uses
            while (--usageCount > -2) {
                EC2Computer computer = computerWithUsageLimit(usageCount);
                Executor executor = new Executor(computer, 0);
                rs.taskAccepted(executor, null);
                if (!computer.isAcceptingTasks()) {
                    rs.taskCompleted(executor, null, 0);
                }
                // As we want to terminate agent both for usageCount 1 & 0 - setting this to true
                if (usageCount == 1 || usageCount == 0) {
                    assertTrue(terminateCalled.get(), "Expected " + usageCount + " to be " + true);
                    // Reset the assumption
                    terminateCalled.set(false);
                } else {
                    assertEquals(
                            expected.get(i),
                            terminateCalled.get(),
                            "Expected " + usageCount + " to be " + expected.get(i));
                }
            }
        }
    }

    private EC2Computer computerWithUsageLimit(final int usageLimit) throws Exception {
        final EC2AbstractSlave slave =
                new EC2AbstractSlave(
                        "name",
                        "id",
                        "description",
                        "fs",
                        1,
                        null,
                        "label",
                        null,
                        null,
                        "init",
                        "tmpDir",
                        new ArrayList<>(),
                        "remote",
                        EC2AbstractSlave.DEFAULT_JAVA_PATH,
                        "jvm",
                        false,
                        "idle",
                        null,
                        "cloud",
                        Integer.MAX_VALUE,
                        null,
                        ConnectionStrategy.PRIVATE_IP,
                        usageLimit,
                        Tenancy.Default,
                        EC2AbstractSlave.DEFAULT_METADATA_ENDPOINT_ENABLED,
                        EC2AbstractSlave.DEFAULT_METADATA_TOKENS_REQUIRED,
                        EC2AbstractSlave.DEFAULT_METADATA_HOPS_LIMIT,
                        EC2AbstractSlave.DEFAULT_METADATA_SUPPORTED,
                        EC2AbstractSlave.DEFAULT_ENCLAVE_ENABLED) {
                    @Override
                    public Future<?> terminate() {
                        terminateCalled.set(true);
                        return CompletableFuture.completedFuture(null);
                    }

                    @Override
                    public String getEc2Type() {
                        return null;
                    }
                };
        return new EC2Computer(slave) {
            @Override
            public EC2AbstractSlave getNode() {
                return slave;
            }
        };
    }

    /**
     * Even though the computer is offline, we terminate it if it's not connecting now and the idle timeout expired.
     */
    @Test
    void testTerminateOfflineComputerIfNotConnecting() throws Exception {
        logging.record(hudson.plugins.ec2.EC2RetentionStrategy.class, Level.FINE);
        logging.capture(5);

        // The clock of the retention is set to 5 minutes in the future to pretend the computer is idle. The idle
        // timeout is in minutes and the minimum is 1.
        Instant twoMinutesAgo = Instant.now().plus(Duration.ofMinutes(5));
        long nextCheckAfter = twoMinutesAgo.toEpochMilli();
        Clock clock = Clock.fixed(twoMinutesAgo.plusSeconds(1), zoneId);
        EC2RetentionStrategy rs = new EC2RetentionStrategy("1", clock, nextCheckAfter);

        OfflineCause cause = OfflineCause.create(new NonLocalizable("Testing terminate on offline computer"));

        // A computer returning the real isOffline value and still connecting
        EC2Computer computer = computerWithUpTime(0, 0, null, true);
        computer.setTemporarilyOffline(true, cause);
        // We don't terminate this one
        rs.check(computer);
        assertThat(
                "The computer is not terminated, it should still accept tasks",
                idleTimeoutCalled.get(),
                equalTo(false));
        assertThat(
                logging.getMessages(),
                hasItem(containsString("connecting and still offline, will check if the launch timeout has expired")));

        // A computer returning the real isOffline value and not connecting
        rs = new EC2RetentionStrategy("1", clock, nextCheckAfter);
        EC2Computer computer2 = computerWithUpTime(0, 0, null, false);
        computer.setTemporarilyOffline(true, cause);
        // We terminate this one
        rs.check(computer2);
        assertThat(
                "The computer is terminated, it should not accept more tasks", idleTimeoutCalled.get(), equalTo(true));
        assertThat(
                logging.getMessages(),
                hasItem(
                        containsString(
                                "offline but not connecting, will check if it should be terminated because of the idle time configured")));
    }

    @Issue("https://github.com/jenkinsci/ec2-plugin/issues/1752")
    @Test
    void testDoNotReconnectOfflineIdleComputer() throws Exception {
        logging.record(hudson.plugins.ec2.EC2RetentionStrategy.class, Level.FINE);
        logging.capture(5);

        /*
        Our goal here is to call the EC2RetentionStrategy#check, which invokes the EC2AbstractSlave#idleTimeout.
        To make it possible, the Computer#getIdleStartMilliseconds() should return a value that is matches,
        (Current time - IdleStartTime) > Idle Termination Minutes.

        The mock based setup doesn't allow us to force old value to be returned for `Computer#getIdleStartMilliseconds()`,
        so we bump the Current Time value to +5min1sec to simulate the same behavior.
        */
        Instant fiveMinutesFromNow = Instant.now().plus(Duration.ofMinutes(5));
        long nextCheckAfter = fiveMinutesFromNow.toEpochMilli();
        Clock clock = Clock.fixed(fiveMinutesFromNow.plusSeconds(1), zoneId);
        EC2RetentionStrategy rs = new EC2RetentionStrategy("1", clock, nextCheckAfter);

        // mock computer marked offline
        EC2Computer computer = computerWithUpTime(0, 0, null, false);
        computer.setTemporarilyOffline(true, OfflineCause.create(new NonLocalizable("test offline")));

        // run the EC2RetentionStrategy#check
        rs.check(computer);

        // assert log line that appears just before the EC2AbstractSlave#idleTimeout call
        assertThat(logging.getMessages(), hasItem(containsString("Idle timeout of " + computer.getName() + " after")));

        // The idle timeout still expires and the instance is idle-terminated.
        assertThat(
                "The mock sets `idleTimeoutCalled` to true, if EC2AbstractSlave#idleTimeout is called",
                idleTimeoutCalled.get(),
                is(true));

        // Also assert there was no reconnection attempt logs.
        assertThat(
                "No reconnection logs", logging.getMessages(), not(hasItem(containsString("Attempting to reconnect"))));
    }

    /**
     * Do not terminate an instance if a computer just launched, and the
     * retention strategy timeout has not expired yet. The quirks with idle timeout
     * are now correctly accounted for nodes that have been stopped and started
     * again (i.e termination policy is stop, rather than terminate).
     * <p>
     * How does the test below work: for our "mock" EC2Computer, idle start time
     * is always the time when the object has been created, and we cannot
     * easily control idle start time in a test suite as the relevant method to override
     * is declared final.
     * <p>
     * We can achieve the same result where idle start time is < launch time
     * by manipulating the node launch time variables. Since, as we said, idle
     * start time is always now, what we end up doing is tricking the node
     * into returning a launch time in the future. To do this we pass a negative
     * value for minutes to {@link #computerWithUpTime(int, int, Boolean, Boolean)}.
     * <p>
     * Now if we set retention time to something bigger than the computer uptime
     * we can reproduce the issue, and prove its resolution.
     * <p>
     * The time at which we perform the check must be < than computer uptime
     * plus the retention interval.
     */
    @Test
    void testDoNotTerminateInstancesJustBooted() throws Exception {
        logging.record(hudson.plugins.ec2.EC2RetentionStrategy.class, Level.FINE);
        logging.capture(5);
        final int COMPUTER_UPTIME_MINUTES = 5;
        final int RETENTION_MINUTES = 5;
        final int CHECK_TIME_MINUTES = COMPUTER_UPTIME_MINUTES + RETENTION_MINUTES - 1;
        final Instant checkTime = Instant.now().plus(Duration.ofMinutes(CHECK_TIME_MINUTES));
        new EC2RetentionStrategy(
                        String.format("%d", RETENTION_MINUTES),
                        Clock.fixed(checkTime.plusSeconds(1), zoneId),
                        checkTime.toEpochMilli())
                .check(computerWithUpTime(-COMPUTER_UPTIME_MINUTES, 0, null, false));
        assertThat("The computer is terminated, but should not be", idleTimeoutCalled.get(), equalTo(false));
        assertThat(
                logging.getMessages(),
                hasItem(
                        containsString(
                                "offline but not connecting, will check if it should be terminated because of the idle time configured")));
    }

    /**
     * Ensure that we terminate instances that stay unconnected, as soon as
     * termination time expires.
     */
    @Test
    void testCleanupUnconnectedInstanceAfterTerminationTime() throws Exception {
        logging.record(hudson.plugins.ec2.EC2RetentionStrategy.class, Level.FINE);
        logging.capture(5);
        final int COMPUTER_UPTIME_MINUTES = 5;
        final int RETENTION_MINUTES = 5;
        final int CHECK_TIME_MINUTES = COMPUTER_UPTIME_MINUTES + RETENTION_MINUTES + 1;
        final Instant checkTime = Instant.now().plus(Duration.ofMinutes(CHECK_TIME_MINUTES));
        new EC2RetentionStrategy(
                        String.format("%d", RETENTION_MINUTES),
                        Clock.fixed(checkTime.plusSeconds(1), zoneId),
                        checkTime.toEpochMilli())
                .check(computerWithUpTime(-COMPUTER_UPTIME_MINUTES, 0, null, false));
        assertThat("The computer is not terminated, but should be", idleTimeoutCalled.get(), equalTo(true));
        assertThat(
                logging.getMessages(),
                hasItem(
                        containsString(
                                "offline but not connecting, will check if it should be terminated because of the idle time configured")));
    }

    /**
     * Idle time must be counted from the moment the agent became usable, not from when the EC2
     * instance was launched. An instance that spent a long time running a user data or init script
     * would otherwise arrive with part of its idle budget already spent.
     * <p>
     * As explained on {@link #testDoNotTerminateInstancesJustBooted()}, the mock computer always
     * reports its creation time as the idle start time, so the readiness timestamp is placed in the
     * future to model an agent whose idle clock started before it finished coming online.
     */
    @Test
    @Issue("JENKINS-23792")
    void testIdleTimeoutMeasuredFromAgentReadyNotInstanceLaunch() throws Exception {
        final int COMPUTER_UPTIME_MINUTES = 20;
        final int BOOT_MINUTES = 5;
        final int RETENTION_MINUTES = 5;
        // Late enough that the launch time baseline would terminate, early enough that the
        // readiness baseline leaves a minute of the idle budget.
        final int CHECK_TIME_MINUTES = BOOT_MINUTES + RETENTION_MINUTES - 1;
        final Instant readyAt = Instant.now().plus(Duration.ofMinutes(BOOT_MINUTES));
        final Instant checkTime = Instant.now().plus(Duration.ofMinutes(CHECK_TIME_MINUTES));

        new EC2RetentionStrategy(
                        String.format("%d", RETENTION_MINUTES),
                        Clock.fixed(checkTime.plusSeconds(1), zoneId),
                        checkTime.toEpochMilli())
                .check(computerWithUpTime(COMPUTER_UPTIME_MINUTES, 0, false, false, readyAt.toEpochMilli()));

        assertThat(
                "The computer was idle-terminated using the EC2 launch time rather than the time it became ready",
                idleTimeoutCalled.get(),
                equalTo(false));
    }

    /**
     * The counterpart to the above: once the agent really has been idle past the timeout, measured
     * from when it came online, it must still be terminated.
     */
    @Test
    @Issue("JENKINS-23792")
    void testIdleTimeoutStillFiresOnceReadyAgentExceedsTimeout() throws Exception {
        final int COMPUTER_UPTIME_MINUTES = 20;
        final int BOOT_MINUTES = 5;
        final int RETENTION_MINUTES = 5;
        final int CHECK_TIME_MINUTES = BOOT_MINUTES + RETENTION_MINUTES + 1;
        final Instant readyAt = Instant.now().plus(Duration.ofMinutes(BOOT_MINUTES));
        final Instant checkTime = Instant.now().plus(Duration.ofMinutes(CHECK_TIME_MINUTES));

        new EC2RetentionStrategy(
                        String.format("%d", RETENTION_MINUTES),
                        Clock.fixed(checkTime.plusSeconds(1), zoneId),
                        checkTime.toEpochMilli())
                .check(computerWithUpTime(COMPUTER_UPTIME_MINUTES, 0, false, false, readyAt.toEpochMilli()));

        assertThat("The computer is not terminated, but should be", idleTimeoutCalled.get(), equalTo(true));
    }

    /**
     * A spare the label's target is still counting on outlives its idle timeout. Reclaiming it
     * would pay for the same capacity twice, once for the instance thrown away and again for the
     * one the very next pass provisions in its place, and leave a build waiting for the boot in
     * between.
     */
    @Test
    void testAnIdleSpareTheTargetStillWantsIsNotReclaimed() throws Exception {
        final int RETENTION_MINUTES = 5;
        HotSpareConfigByLabel rule = new HotSpareConfigByLabel("ttt");
        rule.setScalingFactor(5);
        rule.setIdleTimeoutMinutes(RETENTION_MINUTES);
        // The mock agents report cloudName "cloud", which is how the strategy finds the rule.
        EC2Cloud cloud =
                new EC2Cloud("cloud", true, "abc", "us-east-1", null, "ghi", "20", Collections.emptyList(), null, null);
        cloud.setHotSpareConfigsByLabel(List.of(rule));
        r.jenkins.clouds.add(cloud);
        HotSpareDemand.reset();
        assertThat(HotSpareDemand.of(cloud, "ttt").updateTarget(rule, 0, 0, 5, 0), equalTo(5));

        final int BOOT_MINUTES = 5;
        final Instant readyAt = Instant.now().plus(Duration.ofMinutes(BOOT_MINUTES));
        final Instant checkTime = Instant.now().plus(Duration.ofMinutes(BOOT_MINUTES + RETENTION_MINUTES + 1));

        new EC2RetentionStrategy(
                        String.format("%d", RETENTION_MINUTES),
                        Clock.fixed(checkTime.plusSeconds(1), zoneId),
                        checkTime.toEpochMilli())
                .check(computerWithUpTime(20, 0, false, false, readyAt.toEpochMilli()));

        assertThat(
                "the spare should have been kept for the label that is still counting on it",
                idleTimeoutCalled.get(),
                equalTo(false));
        assertThat(
                "keeping a wanted spare should not move the target",
                HotSpareDemand.of(cloud, "ttt").getTarget(),
                equalTo(5));
    }

    /**
     * Once the target has faded below the number of spares on hand, the extras are exactly what the
     * idle timeout is for. This is what lets a label scale to nothing: the target reaches its base
     * count and every spare above it is released.
     */
    @Test
    void testAnIdleSpareTheTargetHasGivenUpOnIsReclaimed() throws Exception {
        final int RETENTION_MINUTES = 5;
        HotSpareConfigByLabel rule = new HotSpareConfigByLabel("ttt");
        rule.setScalingFactor(5);
        rule.setIdleTimeoutMinutes(RETENTION_MINUTES);
        EC2Cloud cloud =
                new EC2Cloud("cloud", true, "abc", "us-east-1", null, "ghi", "20", Collections.emptyList(), null, null);
        cloud.setHotSpareConfigsByLabel(List.of(rule));
        r.jenkins.clouds.add(cloud);
        HotSpareDemand.reset();
        // Quiet label, base count of zero: the prediction wants nothing kept warm.
        assertThat(HotSpareDemand.of(cloud, "ttt").updateTarget(rule, 1, 0, 0, 0), equalTo(0));

        final int BOOT_MINUTES = 5;
        final Instant readyAt = Instant.now().plus(Duration.ofMinutes(BOOT_MINUTES));
        final Instant checkTime = Instant.now().plus(Duration.ofMinutes(BOOT_MINUTES + RETENTION_MINUTES + 1));

        new EC2RetentionStrategy(
                        String.format("%d", RETENTION_MINUTES),
                        Clock.fixed(checkTime.plusSeconds(1), zoneId),
                        checkTime.toEpochMilli())
                .check(computerWithUpTime(20, 0, false, false, readyAt.toEpochMilli()));

        assertThat("the surplus spare should have been reclaimed", idleTimeoutCalled.get(), equalTo(true));
    }

    /**
     * A template carrying several labels can be covered by a rule for each of them, and they will
     * not agree about how many spares are wanted. The agent is kept while any of them is still
     * counting on it, so a small rule cannot take away what a bigger one is holding.
     */
    @Test
    void testASpareOneRuleStillWantsIsKeptFromARuleThatHasGivenUp() throws Exception {
        final int RETENTION_MINUTES = 5;
        // Listed first, so the rule that has given up is also the one the idle timeout comes from.
        HotSpareConfigByLabel small = hotSpareRule("other", RETENTION_MINUTES);
        HotSpareConfigByLabel big = hotSpareRule("ttt", RETENTION_MINUTES);
        EC2Cloud cloud = cloudWithHotSpareRules(List.of(small, big));
        assertThat(HotSpareDemand.of(cloud, "other").updateTarget(small, 1, 0, 0, 0), equalTo(0));
        assertThat(HotSpareDemand.of(cloud, "ttt").updateTarget(big, 0, 0, 5, 0), equalTo(5));

        checkASpare(RETENTION_MINUTES, templateWithIdleTermination(null, "ttt other"));

        assertThat(
                "the label still counting on the spare should have kept it", idleTimeoutCalled.get(), equalTo(false));
    }

    /**
     * The other side of that: being covered by several rules is not itself a reason to keep an
     * agent, so once every one of them has given up it goes.
     */
    @Test
    void testASpareIsReclaimedOnceEveryRuleCoveringItHasGivenUp() throws Exception {
        final int RETENTION_MINUTES = 5;
        HotSpareConfigByLabel small = hotSpareRule("other", RETENTION_MINUTES);
        HotSpareConfigByLabel big = hotSpareRule("ttt", RETENTION_MINUTES);
        EC2Cloud cloud = cloudWithHotSpareRules(List.of(small, big));
        assertThat(HotSpareDemand.of(cloud, "other").updateTarget(small, 1, 0, 0, 0), equalTo(0));
        assertThat(HotSpareDemand.of(cloud, "ttt").updateTarget(big, 1, 0, 0, 0), equalTo(0));

        checkASpare(RETENTION_MINUTES, templateWithIdleTermination(null, "ttt other"));

        assertThat("no rule wants the spare any more", idleTimeoutCalled.get(), equalTo(true));
    }

    private static HotSpareConfigByLabel hotSpareRule(String label, int idleTimeoutMinutes) {
        HotSpareConfigByLabel rule = new HotSpareConfigByLabel(label);
        rule.setScalingFactor(5);
        rule.setIdleTimeoutMinutes(idleTimeoutMinutes);
        return rule;
    }

    /** The mock agents report cloudName "cloud", which is how the strategy finds the rules. */
    private EC2Cloud cloudWithHotSpareRules(List<HotSpareConfigByLabel> rules) {
        EC2Cloud cloud =
                new EC2Cloud("cloud", true, "abc", "us-east-1", null, "ghi", "20", Collections.emptyList(), null, null);
        cloud.setHotSpareConfigsByLabel(rules);
        r.jenkins.clouds.add(cloud);
        HotSpareDemand.reset();
        return cloud;
    }

    /** Runs a retention check on an agent that has been idle well past its termination time. */
    private void checkASpare(int retentionMinutes, SlaveTemplate template) throws Exception {
        final int BOOT_MINUTES = 5;
        final Instant readyAt = Instant.now().plus(Duration.ofMinutes(BOOT_MINUTES));
        final Instant checkTime = Instant.now().plus(Duration.ofMinutes(BOOT_MINUTES + retentionMinutes + 1));

        new EC2RetentionStrategy(
                        String.format("%d", retentionMinutes),
                        Clock.fixed(checkTime.plusSeconds(1), zoneId),
                        checkTime.toEpochMilli())
                .check(computerWithUpTime(
                        20, 0, false, false, readyAt.toEpochMilli(), 0L, Integer.MAX_VALUE, template));
    }

    /**
     * A template that only keeps instances during a time range stops being warm capacity outside
     * it, whatever the label's target says. Otherwise a rule would hold the agent around the clock
     * and undo the schedule the admin configured to avoid paying for it.
     */
    @Test
    void testAnIdleSpareIsReclaimedOnceItsTemplateScheduleCloses() throws Exception {
        final int RETENTION_MINUTES = 5;
        HotSpareConfigByLabel rule = new HotSpareConfigByLabel("ttt");
        rule.setScalingFactor(5);
        rule.setIdleTimeoutMinutes(RETENTION_MINUTES);
        EC2Cloud cloud =
                new EC2Cloud("cloud", true, "abc", "us-east-1", null, "ghi", "20", Collections.emptyList(), null, null);
        cloud.setHotSpareConfigsByLabel(List.of(rule));
        r.jenkins.clouds.add(cloud);
        HotSpareDemand.reset();
        assertThat(
                "the label wants spares", HotSpareDemand.of(cloud, "ttt").updateTarget(rule, 0, 0, 5, 0), equalTo(5));

        MinimumNumberOfInstancesTimeRangeConfig window = new MinimumNumberOfInstancesTimeRangeConfig();
        window.setMinimumNoInstancesActiveTimeRangeFrom("11:00");
        window.setMinimumNoInstancesActiveTimeRangeTo("15:00");
        window.setTuesday(true);
        SlaveTemplate template = templateWithIdleTermination(null);
        template.setMinimumNumberOfInstancesTimeRangeConfig(window);
        // Tuesday evening: the template is past the hours it keeps instances for.
        LocalDateTime outsideTheWindow = LocalDateTime.of(2019, Month.SEPTEMBER, 24, 18, 0);
        MinimumInstanceChecker.clock =
                Clock.fixed(outsideTheWindow.atZone(ZoneId.systemDefault()).toInstant(), ZoneId.systemDefault());

        final int BOOT_MINUTES = 5;
        final Instant readyAt = Instant.now().plus(Duration.ofMinutes(BOOT_MINUTES));
        final Instant checkTime = Instant.now().plus(Duration.ofMinutes(BOOT_MINUTES + RETENTION_MINUTES + 1));

        new EC2RetentionStrategy(
                        String.format("%d", RETENTION_MINUTES),
                        Clock.fixed(checkTime.plusSeconds(1), zoneId),
                        checkTime.toEpochMilli())
                .check(computerWithUpTime(
                        20, 0, false, false, readyAt.toEpochMilli(), 0L, Integer.MAX_VALUE, template));

        assertThat(
                "the spare should have been reclaimed once its template went off schedule",
                idleTimeoutCalled.get(),
                equalTo(true));
    }

    /**
     * An agent that has not connected yet is left alone until its grace period expires.
     */
    @Test
    void testGracePeriodNotExpiredLeavesOfflineAgentAlone() throws Exception {
        final int GRACE_MINUTES = 10;
        final Instant provisionedAt = Instant.now();
        final Instant checkTime = provisionedAt.plus(Duration.ofMinutes(GRACE_MINUTES - 5));

        new EC2RetentionStrategy("30", Clock.fixed(checkTime.plusSeconds(1), zoneId), checkTime.toEpochMilli())
                .check(computerWithUpTime(
                        5,
                        0,
                        true,
                        false,
                        0L,
                        provisionedAt.toEpochMilli(),
                        Integer.MAX_VALUE,
                        templateWithGracePeriod(GRACE_MINUTES, true)));

        assertThat("The agent was discarded inside its grace period", graceTimeoutCalled.get(), equalTo(false));
        assertThat("The agent was idle-terminated inside its grace period", idleTimeoutCalled.get(), equalTo(false));
    }

    /**
     * Grace period expired with discarding enabled: the instance goes away, and the log names the
     * grace period rather than the launch timeout as the reason.
     */
    @Test
    void testGracePeriodExpiredDiscardsAgentThatNeverCameOnline() throws Exception {
        final int GRACE_MINUTES = 10;
        final Instant provisionedAt = Instant.now();
        final Instant checkTime = provisionedAt.plus(Duration.ofMinutes(GRACE_MINUTES + 1));

        new EC2RetentionStrategy("30", Clock.fixed(checkTime.plusSeconds(1), zoneId), checkTime.toEpochMilli())
                .check(computerWithUpTime(
                        GRACE_MINUTES + 1,
                        0,
                        true,
                        false,
                        0L,
                        provisionedAt.toEpochMilli(),
                        Integer.MAX_VALUE,
                        templateWithGracePeriod(GRACE_MINUTES, true)));

        assertThat(
                "The agent never came online and was not discarded at the grace deadline",
                graceTimeoutCalled.get(),
                equalTo(true));
    }

    /**
     * Grace period expired with discarding disabled: the idle clock starts at the grace deadline,
     * so the agent survives until the idle termination time has also elapsed.
     */
    @Test
    void testGracePeriodExpiredWithoutDiscardStartsIdleClock() throws Exception {
        final int GRACE_MINUTES = 10;
        final int RETENTION_MINUTES = 5;
        final Instant provisionedAt = Instant.now();

        final Instant beforeIdleTimeout = provisionedAt.plus(Duration.ofMinutes(GRACE_MINUTES + 1));
        new EC2RetentionStrategy(
                        String.format("%d", RETENTION_MINUTES),
                        Clock.fixed(beforeIdleTimeout.plusSeconds(1), zoneId),
                        beforeIdleTimeout.toEpochMilli())
                .check(computerWithUpTime(
                        GRACE_MINUTES + 1,
                        0,
                        true,
                        false,
                        0L,
                        provisionedAt.toEpochMilli(),
                        Integer.MAX_VALUE,
                        templateWithGracePeriod(GRACE_MINUTES, false)));
        assertThat("The agent was discarded although discarding is disabled", graceTimeoutCalled.get(), equalTo(false));
        assertThat("The idle clock did not restart at the grace deadline", idleTimeoutCalled.get(), equalTo(false));

        final Instant afterIdleTimeout = provisionedAt.plus(Duration.ofMinutes(GRACE_MINUTES + RETENTION_MINUTES + 1));
        new EC2RetentionStrategy(
                        String.format("%d", RETENTION_MINUTES),
                        Clock.fixed(afterIdleTimeout.plusSeconds(1), zoneId),
                        afterIdleTimeout.toEpochMilli())
                .check(computerWithUpTime(
                        GRACE_MINUTES + RETENTION_MINUTES + 1,
                        0,
                        true,
                        false,
                        0L,
                        provisionedAt.toEpochMilli(),
                        Integer.MAX_VALUE,
                        templateWithGracePeriod(GRACE_MINUTES, false)));
        assertThat(
                "The agent was not idle-terminated after the grace period plus the idle timeout",
                idleTimeoutCalled.get(),
                equalTo(true));
    }

    /**
     * Regression guard for the relocated early return: a template configured never to idle-terminate
     * must still have its grace period enforced.
     */
    @Test
    void testGracePeriodEnforcedWhenIdleTerminationIsDisabled() throws Exception {
        final int GRACE_MINUTES = 10;
        final Instant provisionedAt = Instant.now();
        final Instant checkTime = provisionedAt.plus(Duration.ofMinutes(GRACE_MINUTES + 1));

        new EC2RetentionStrategy("0", Clock.fixed(checkTime.plusSeconds(1), zoneId), checkTime.toEpochMilli())
                .check(computerWithUpTime(
                        GRACE_MINUTES + 1,
                        0,
                        true,
                        false,
                        0L,
                        provisionedAt.toEpochMilli(),
                        Integer.MAX_VALUE,
                        templateWithGracePeriod(GRACE_MINUTES, true)));

        assertThat(
                "Idle termination being disabled suppressed the grace period", graceTimeoutCalled.get(), equalTo(true));
    }

    /**
     * The grace period and the launch timeout run independently, and the shorter one wins: a still
     * connecting agent whose launch timeout has expired is terminated even though its longer grace
     * period has not.
     */
    @Test
    void testShorterLaunchTimeoutWinsOverGracePeriod() throws Exception {
        final int GRACE_MINUTES = 10;
        final int LAUNCH_TIMEOUT_SECONDS = 60;
        final Instant provisionedAt = Instant.now();
        final Instant checkTime = provisionedAt.plus(Duration.ofMinutes(GRACE_MINUTES - 5));

        new EC2RetentionStrategy("30", Clock.fixed(checkTime.plusSeconds(1), zoneId), checkTime.toEpochMilli())
                .check(computerWithUpTime(
                        5,
                        0,
                        true,
                        true,
                        0L,
                        provisionedAt.toEpochMilli(),
                        LAUNCH_TIMEOUT_SECONDS,
                        templateWithGracePeriod(GRACE_MINUTES, true)));

        assertThat("The grace period suppressed the shorter launch timeout", launchTimeoutCalled.get(), equalTo(true));
        assertThat("The grace period expired early", graceTimeoutCalled.get(), equalTo(false));
    }

    @Issue("1967")
    @Test
    void testProvisionedAtBeforeTimeout() throws Exception {
        final Instant checkTime = Instant.now();
        final int LAUNCH_TIMEOUT_SECONDS = 60;

        // One second before the timeout
        final Instant provisionedAt = checkTime.minus(Duration.ofSeconds(LAUNCH_TIMEOUT_SECONDS - 1));

        new EC2RetentionStrategy("30", Clock.fixed(checkTime.plusSeconds(1), zoneId), checkTime.toEpochMilli())
                .check(computerWithUpTime(
                        5,
                        0,
                        true,
                        true,
                        0L,
                        provisionedAt.toEpochMilli(),
                        LAUNCH_TIMEOUT_SECONDS,
                        null));

        assertThat("Launch timeout is checked using the provision time, which is below the timeout",
                   launchTimeoutCalled.get(), equalTo(false));
    }

    @Issue("1967")
    @Test
    void testProvisionedAtAfterTimeout() throws Exception {
        final Instant checkTime = Instant.now();
        final int LAUNCH_TIMEOUT_SECONDS = 60;

        // One second after the timeout
        final Instant provisionedAt = checkTime.minus(Duration.ofSeconds(LAUNCH_TIMEOUT_SECONDS + 1));

        new EC2RetentionStrategy("30", Clock.fixed(checkTime.plusSeconds(1), zoneId), checkTime.toEpochMilli())
                .check(computerWithUpTime(
                        5,
                        0,
                        true,
                        true,
                        0L,
                        provisionedAt.toEpochMilli(),
                        LAUNCH_TIMEOUT_SECONDS,
                        null));

        assertThat("Launch timeout is checked using the provision time, which is above the timeout",
                   launchTimeoutCalled.get(), equalTo(true));
    }

    /**
     * A node reloaded from disk loses its transient timestamps, but {@code EC2Computer} falls back to
     * {@code Computer#getConnectTime()} for an agent whose channel is already up. Such an agent must
     * not be discarded no matter how long ago it was provisioned.
     */
    @Test
    void testAgentReportedOnlineIsNotDiscardedAfterGracePeriod() throws Exception {
        final int GRACE_MINUTES = 10;
        final Instant provisionedAt = Instant.now().minus(Duration.ofHours(3));
        final Instant checkTime = Instant.now();

        new EC2RetentionStrategy("0", Clock.fixed(checkTime.plusSeconds(1), zoneId), checkTime.toEpochMilli())
                .check(computerWithUpTime(
                        180,
                        0,
                        true,
                        false,
                        checkTime.minus(Duration.ofMinutes(1)).toEpochMilli(),
                        provisionedAt.toEpochMilli(),
                        Integer.MAX_VALUE,
                        templateWithGracePeriod(GRACE_MINUTES, true)));

        assertThat(
                "An agent whose channel is up was discarded by the grace period",
                graceTimeoutCalled.get(),
                equalTo(false));
    }

    /**
     * A cloud-level hot spare rule supplies the grace period for the labels it covers, even when
     * the template itself configures none.
     */
    @Test
    void testLabelRuleGracePeriodIsEnforcedWithoutTemplateConfiguration() throws Exception {
        final int GRACE_MINUTES = 10;
        HotSpareConfigByLabel rule = new HotSpareConfigByLabel("ttt");
        rule.setGracePeriodMinutes(GRACE_MINUTES);
        rule.setDiscardAfterGracePeriod(true);
        // The mock agents report cloudName "cloud", which is how the strategy finds the rule.
        EC2Cloud cloud =
                new EC2Cloud("cloud", true, "abc", "us-east-1", null, "ghi", "20", Collections.emptyList(), null, null);
        cloud.setHotSpareConfigsByLabel(List.of(rule));
        r.jenkins.clouds.add(cloud);

        final Instant provisionedAt = Instant.now();
        final Instant checkTime = provisionedAt.plus(Duration.ofMinutes(GRACE_MINUTES + 1));

        new EC2RetentionStrategy("0", Clock.fixed(checkTime.plusSeconds(1), zoneId), checkTime.toEpochMilli())
                .check(computerWithUpTime(
                        GRACE_MINUTES + 1, 0, true, false, 0L, provisionedAt.toEpochMilli(), Integer.MAX_VALUE, null));

        assertThat("the label rule's grace period was not applied", graceTimeoutCalled.get(), equalTo(true));
    }

    @Test
    void testInternalCheckRespectsWait() throws Exception {
        List<Boolean> expected = new ArrayList<>();
        EC2Computer computer = computerWithUpTime(0, 0);
        List<int[]> upTimeAndCheckAfter = new ArrayList<>();

        upTimeAndCheckAfter.add(new int[] {0, -1});
        expected.add(true);
        upTimeAndCheckAfter.add(new int[] {30, 60});
        expected.add(false);
        upTimeAndCheckAfter.add(new int[] {60, 60});
        expected.add(false);
        upTimeAndCheckAfter.add(new int[] {61, 60});
        expected.add(true);

        Instant now = Instant.now();
        for (int i = 0; i < upTimeAndCheckAfter.size(); i++) {
            int[] t = upTimeAndCheckAfter.get(i);
            int startingUptime = t[0];
            boolean expectCallCheck = expected.get(i);
            long nextCheckAfter = now.plusSeconds(t[1]).toEpochMilli();
            EC2RetentionStrategy rs;
            if (i > 0) {
                Clock clock = Clock.fixed(now.plusSeconds(startingUptime), zoneId);
                rs = new EC2RetentionStrategy("1", clock, nextCheckAfter);
            } else {
                rs = new EC2RetentionStrategy("1");
            }
            checkRetentionStrategy(rs, computer);
            String action = expected.get(i) ? "call" : "not call";
            long newNextCheckAfter = rs.getNextCheckAfter();
            assertEquals(
                    expectCallCheck,
                    nextCheckAfter != newNextCheckAfter,
                    String.format("Expected elapsed time of %s ms to %s internalCheck.", startingUptime, action));
        }
    }

    @Test
    void testRetentionDespiteIdleWithMinimumInstances() throws Exception {

        SlaveTemplate template = new SlaveTemplate(
                "ami1",
                EC2AbstractSlave.TEST_ZONE,
                null,
                "default",
                "foo",
                InstanceType.M1_LARGE.toString(),
                false,
                "ttt",
                Node.Mode.NORMAL,
                "foo ami",
                "bar",
                "bbb",
                "aaa",
                "10",
                "fff",
                null,
                EC2AbstractSlave.DEFAULT_JAVA_PATH,
                "-Xmx1g",
                false,
                "subnet 456",
                null,
                null,
                2,
                0,
                "10",
                null,
                true,
                true,
                "",
                false,
                "",
                false,
                false,
                true,
                ConnectionStrategy.PRIVATE_IP,
                -1,
                Collections.emptyList(),
                null,
                Tenancy.Default,
                EbsEncryptRootVolume.DEFAULT,
                EC2AbstractSlave.DEFAULT_METADATA_ENDPOINT_ENABLED,
                EC2AbstractSlave.DEFAULT_METADATA_TOKENS_REQUIRED,
                EC2AbstractSlave.DEFAULT_METADATA_HOPS_LIMIT,
                EC2AbstractSlave.DEFAULT_METADATA_SUPPORTED,
                EC2AbstractSlave.DEFAULT_ENCLAVE_ENABLED);
        SSHCredentialHelper.assureSshCredentialAvailableThroughCredentialProviders("ghi");
        EC2Cloud cloud = new EC2Cloud(
                "us-east-1",
                true,
                "abc",
                "us-east-1",
                null,
                "ghi",
                "3",
                Collections.singletonList(template),
                "roleArn",
                "roleSessionName");
        r.jenkins.clouds.add(cloud);
        r.configRoundtrip();

        List<EC2Computer> computers = Arrays.stream(r.jenkins.getComputers())
                .filter(EC2Computer.class::isInstance)
                .map(computer -> (EC2Computer) computer)
                .collect(Collectors.toList());

        // Should have two agents before any checking
        assertEquals(2, computers.size());

        Instant now = Instant.now();
        Clock clock = Clock.fixed(now, zoneId);
        EC2RetentionStrategy rs = new EC2RetentionStrategy("-2", clock, now.toEpochMilli() - 1);
        checkRetentionStrategy(rs, computers.get(0));

        computers = Arrays.stream(r.jenkins.getComputers())
                .filter(EC2Computer.class::isInstance)
                .map(computer -> (EC2Computer) computer)
                .collect(Collectors.toList());

        // Should have two agents after check too
        assertEquals(2, computers.size());
        assertEquals(2, AmazonEC2FactoryMockImpl.instances.size());

        // Add a new agent
        cloud.provision(template, 1);

        computers = Arrays.stream(r.jenkins.getComputers())
                .filter(EC2Computer.class::isInstance)
                .map(computer -> (EC2Computer) computer)
                .collect(Collectors.toList());

        // Should have three agents before any checking
        assertEquals(3, computers.size());
        assertEquals(3, AmazonEC2FactoryMockImpl.instances.size());

        rs = new EC2RetentionStrategy("-2", clock, now.toEpochMilli() - 1);
        checkRetentionStrategy(rs, computers.get(0));

        computers = Arrays.stream(r.jenkins.getComputers())
                .filter(EC2Computer.class::isInstance)
                .map(computer -> (EC2Computer) computer)
                .collect(Collectors.toList());

        // Should have two agents after check
        assertEquals(2, computers.size());
        assertEquals(2, AmazonEC2FactoryMockImpl.instances.size());
    }

    @Test
    void testRetentionDespiteIdleWithMinimumInstanceActiveTimeRange() throws Exception {
        SlaveTemplate template = new SlaveTemplate(
                "ami1",
                EC2AbstractSlave.TEST_ZONE,
                null,
                "default",
                "foo",
                InstanceType.M1_LARGE.toString(),
                false,
                "ttt",
                Node.Mode.NORMAL,
                "foo ami",
                "bar",
                "bbb",
                "aaa",
                "10",
                "fff",
                null,
                EC2AbstractSlave.DEFAULT_JAVA_PATH,
                "-Xmx1g",
                false,
                "subnet 456",
                null,
                null,
                2,
                0,
                "10",
                null,
                true,
                true,
                "",
                false,
                "",
                false,
                false,
                true,
                ConnectionStrategy.PRIVATE_IP,
                -1,
                Collections.emptyList(),
                null,
                Tenancy.Default,
                EbsEncryptRootVolume.DEFAULT,
                EC2AbstractSlave.DEFAULT_METADATA_ENDPOINT_ENABLED,
                EC2AbstractSlave.DEFAULT_METADATA_TOKENS_REQUIRED,
                EC2AbstractSlave.DEFAULT_METADATA_HOPS_LIMIT,
                EC2AbstractSlave.DEFAULT_METADATA_SUPPORTED,
                EC2AbstractSlave.DEFAULT_ENCLAVE_ENABLED);

        MinimumNumberOfInstancesTimeRangeConfig minimumNumberOfInstancesTimeRangeConfig =
                new MinimumNumberOfInstancesTimeRangeConfig();
        minimumNumberOfInstancesTimeRangeConfig.setMinimumNoInstancesActiveTimeRangeFrom("11:00");
        minimumNumberOfInstancesTimeRangeConfig.setMinimumNoInstancesActiveTimeRangeTo("15:00");
        minimumNumberOfInstancesTimeRangeConfig.setMonday(false);
        minimumNumberOfInstancesTimeRangeConfig.setTuesday(true);
        template.setMinimumNumberOfInstancesTimeRangeConfig(minimumNumberOfInstancesTimeRangeConfig);

        LocalDateTime localDateTime = LocalDateTime.of(2019, Month.SEPTEMBER, 24, 12, 0); // Tuesday

        // Set fixed clock to be able to test properly
        MinimumInstanceChecker.clock =
                Clock.fixed(localDateTime.atZone(ZoneId.systemDefault()).toInstant(), ZoneId.systemDefault());
        SSHCredentialHelper.assureSshCredentialAvailableThroughCredentialProviders("ghi");
        EC2Cloud cloud = new EC2Cloud(
                "us-east-1",
                true,
                "abc",
                "us-east-1",
                null,
                "ghi",
                "3",
                Collections.singletonList(template),
                "roleArn",
                "roleSessionName");
        r.jenkins.clouds.add(cloud);
        r.configRoundtrip();

        List<EC2Computer> computers = Arrays.stream(r.jenkins.getComputers())
                .filter(EC2Computer.class::isInstance)
                .map(computer -> (EC2Computer) computer)
                .collect(Collectors.toList());

        // Should have two agents before any checking
        assertEquals(2, computers.size());

        Instant now = Instant.now();
        Clock clock = Clock.fixed(now, zoneId);
        EC2RetentionStrategy rs = new EC2RetentionStrategy("-2", clock, now.toEpochMilli() - 1);
        checkRetentionStrategy(rs, computers.get(0));

        computers = Arrays.stream(r.jenkins.getComputers())
                .filter(EC2Computer.class::isInstance)
                .map(computer -> (EC2Computer) computer)
                .toList();

        // Should have two agents after check too
        assertEquals(2, computers.size());
        assertEquals(2, AmazonEC2FactoryMockImpl.instances.size());
    }

    @Test
    void testRetentionIdleWithMinimumInstanceInactiveTimeRange() throws Exception {
        SlaveTemplate template = new SlaveTemplate(
                "ami1",
                EC2AbstractSlave.TEST_ZONE,
                null,
                "default",
                "foo",
                InstanceType.M1_LARGE.toString(),
                false,
                "ttt",
                Node.Mode.NORMAL,
                "foo ami",
                "bar",
                "bbb",
                "aaa",
                "10",
                "fff",
                null,
                EC2AbstractSlave.DEFAULT_JAVA_PATH,
                "-Xmx1g",
                false,
                "subnet 456",
                null,
                null,
                2,
                0,
                "10",
                null,
                true,
                true,
                "",
                false,
                "",
                false,
                false,
                true,
                ConnectionStrategy.PRIVATE_IP,
                -1,
                Collections.emptyList(),
                null,
                Tenancy.Default,
                EbsEncryptRootVolume.DEFAULT,
                EC2AbstractSlave.DEFAULT_METADATA_ENDPOINT_ENABLED,
                EC2AbstractSlave.DEFAULT_METADATA_TOKENS_REQUIRED,
                EC2AbstractSlave.DEFAULT_METADATA_HOPS_LIMIT,
                EC2AbstractSlave.DEFAULT_METADATA_SUPPORTED,
                EC2AbstractSlave.DEFAULT_ENCLAVE_ENABLED);

        MinimumNumberOfInstancesTimeRangeConfig minimumNumberOfInstancesTimeRangeConfig =
                new MinimumNumberOfInstancesTimeRangeConfig();
        minimumNumberOfInstancesTimeRangeConfig.setMinimumNoInstancesActiveTimeRangeFrom("11:00");
        minimumNumberOfInstancesTimeRangeConfig.setMinimumNoInstancesActiveTimeRangeTo("15:00");
        minimumNumberOfInstancesTimeRangeConfig.setMonday(false);
        minimumNumberOfInstancesTimeRangeConfig.setTuesday(true);
        template.setMinimumNumberOfInstancesTimeRangeConfig(minimumNumberOfInstancesTimeRangeConfig);

        LocalDateTime localDateTime = LocalDateTime.of(2019, Month.SEPTEMBER, 24, 10, 0); // Tuesday before range

        // Set fixed clock to be able to test properly
        MinimumInstanceChecker.clock =
                Clock.fixed(localDateTime.atZone(ZoneId.systemDefault()).toInstant(), ZoneId.systemDefault());

        EC2Cloud cloud = new EC2Cloud(
                "us-east-1",
                true,
                "abc",
                "us-east-1",
                PrivateKeyHelper.generate(),
                null,
                "3",
                Collections.singletonList(template),
                "roleArn",
                "roleSessionName");
        r.jenkins.clouds.add(cloud);
        r.configRoundtrip();

        List<EC2Computer> computers = Arrays.stream(r.jenkins.getComputers())
                .filter(EC2Computer.class::isInstance)
                .map(computer -> (EC2Computer) computer)
                .toList();

        // Should have zero agents
        assertEquals(0, computers.size());
    }

    @Test
    void testRetentionDespiteIdleWithMinimumInstanceActiveTimeRangeAfterMidnight() throws Exception {
        SlaveTemplate template = new SlaveTemplate(
                "ami1",
                EC2AbstractSlave.TEST_ZONE,
                null,
                "default",
                "foo",
                InstanceType.M1_LARGE.toString(),
                false,
                "ttt",
                Node.Mode.NORMAL,
                "foo ami",
                "bar",
                "bbb",
                "aaa",
                "10",
                "fff",
                null,
                EC2AbstractSlave.DEFAULT_JAVA_PATH,
                "-Xmx1g",
                false,
                "subnet 456",
                null,
                null,
                2,
                0,
                "10",
                null,
                true,
                true,
                "",
                false,
                "",
                false,
                false,
                true,
                ConnectionStrategy.PRIVATE_IP,
                -1,
                Collections.emptyList(),
                null,
                Tenancy.Default,
                EbsEncryptRootVolume.DEFAULT,
                EC2AbstractSlave.DEFAULT_METADATA_ENDPOINT_ENABLED,
                EC2AbstractSlave.DEFAULT_METADATA_TOKENS_REQUIRED,
                EC2AbstractSlave.DEFAULT_METADATA_HOPS_LIMIT,
                EC2AbstractSlave.DEFAULT_METADATA_SUPPORTED,
                EC2AbstractSlave.DEFAULT_ENCLAVE_ENABLED);

        MinimumNumberOfInstancesTimeRangeConfig minimumNumberOfInstancesTimeRangeConfig =
                new MinimumNumberOfInstancesTimeRangeConfig();
        minimumNumberOfInstancesTimeRangeConfig.setMinimumNoInstancesActiveTimeRangeFrom("15:00");
        minimumNumberOfInstancesTimeRangeConfig.setMinimumNoInstancesActiveTimeRangeTo("03:00");
        minimumNumberOfInstancesTimeRangeConfig.setMonday(false);
        minimumNumberOfInstancesTimeRangeConfig.setTuesday(true);
        template.setMinimumNumberOfInstancesTimeRangeConfig(minimumNumberOfInstancesTimeRangeConfig);

        LocalDateTime localDateTime = LocalDateTime.of(2019, Month.SEPTEMBER, 25, 1, 0); // Wednesday

        // Set fixed clock to be able to test properly
        MinimumInstanceChecker.clock =
                Clock.fixed(localDateTime.atZone(ZoneId.systemDefault()).toInstant(), ZoneId.systemDefault());
        SSHCredentialHelper.assureSshCredentialAvailableThroughCredentialProviders("ghi");
        EC2Cloud cloud = new EC2Cloud(
                "us-east-1",
                true,
                "abc",
                "us-east-1",
                null,
                "ghi",
                "3",
                Collections.singletonList(template),
                "roleArn",
                "roleSessionName");
        r.jenkins.clouds.add(cloud);
        r.configRoundtrip();

        List<EC2Computer> computers = Arrays.stream(r.jenkins.getComputers())
                .filter(EC2Computer.class::isInstance)
                .map(computer -> (EC2Computer) computer)
                .collect(Collectors.toList());

        // Should have two agents before any checking
        assertEquals(2, computers.size());

        Instant now = Instant.now();
        Clock clock = Clock.fixed(now, zoneId);
        EC2RetentionStrategy rs = new EC2RetentionStrategy("-2", clock, now.toEpochMilli() - 1);
        checkRetentionStrategy(rs, computers.get(0));

        computers = Arrays.stream(r.jenkins.getComputers())
                .filter(EC2Computer.class::isInstance)
                .map(computer -> (EC2Computer) computer)
                .toList();

        // Should have two agents after check too
        assertEquals(2, computers.size());
        assertEquals(2, AmazonEC2FactoryMockImpl.instances.size());
    }

    @Test
    void testRetentionStopsAfterActiveRangeEnds() throws Exception {
        SlaveTemplate template = new SlaveTemplate(
                "ami1",
                EC2AbstractSlave.TEST_ZONE,
                null,
                "default",
                "foo",
                InstanceType.M1_LARGE.toString(),
                false,
                "ttt",
                Node.Mode.NORMAL,
                "foo ami",
                "bar",
                "bbb",
                "aaa",
                "10",
                "fff",
                null,
                EC2AbstractSlave.DEFAULT_JAVA_PATH,
                "-Xmx1g",
                false,
                "subnet 456",
                null,
                null,
                2,
                0,
                "10",
                null,
                true,
                true,
                "",
                false,
                "",
                false,
                false,
                true,
                ConnectionStrategy.PRIVATE_IP,
                -1,
                Collections.emptyList(),
                null,
                Tenancy.Default,
                EbsEncryptRootVolume.DEFAULT,
                EC2AbstractSlave.DEFAULT_METADATA_ENDPOINT_ENABLED,
                EC2AbstractSlave.DEFAULT_METADATA_TOKENS_REQUIRED,
                EC2AbstractSlave.DEFAULT_METADATA_HOPS_LIMIT,
                EC2AbstractSlave.DEFAULT_METADATA_SUPPORTED,
                EC2AbstractSlave.DEFAULT_ENCLAVE_ENABLED);

        MinimumNumberOfInstancesTimeRangeConfig minimumNumberOfInstancesTimeRangeConfig =
                new MinimumNumberOfInstancesTimeRangeConfig();
        minimumNumberOfInstancesTimeRangeConfig.setMinimumNoInstancesActiveTimeRangeFrom("11:00");
        minimumNumberOfInstancesTimeRangeConfig.setMinimumNoInstancesActiveTimeRangeTo("15:00");
        minimumNumberOfInstancesTimeRangeConfig.setMonday(false);
        minimumNumberOfInstancesTimeRangeConfig.setTuesday(true);
        template.setMinimumNumberOfInstancesTimeRangeConfig(minimumNumberOfInstancesTimeRangeConfig);

        // Set fixed clock to be able to test properly
        LocalDateTime localDateTime = LocalDateTime.of(2019, Month.SEPTEMBER, 24, 14, 0); // Tuesday
        MinimumInstanceChecker.clock =
                Clock.fixed(localDateTime.atZone(ZoneId.systemDefault()).toInstant(), ZoneId.systemDefault());

        SSHCredentialHelper.assureSshCredentialAvailableThroughCredentialProviders("ghi");
        EC2Cloud cloud = new EC2Cloud(
                "us-east-1",
                true,
                "abc",
                "us-east-1",
                null,
                "ghi",
                "3",
                Collections.singletonList(template),
                "roleArn",
                "roleSessionName");
        r.jenkins.clouds.add(cloud);
        r.configRoundtrip();

        List<EC2Computer> computers = Arrays.stream(r.jenkins.getComputers())
                .filter(EC2Computer.class::isInstance)
                .map(computer -> (EC2Computer) computer)
                .collect(Collectors.toList());

        // Should have two agents before any checking
        assertEquals(2, computers.size());

        // Set fixed clock to after active period
        localDateTime = LocalDateTime.of(2019, Month.SEPTEMBER, 24, 16, 0); // Tuesday
        MinimumInstanceChecker.clock =
                Clock.fixed(localDateTime.atZone(ZoneId.systemDefault()).toInstant(), ZoneId.systemDefault());

        Instant now = Instant.now();
        Clock clock = Clock.fixed(now, zoneId);
        EC2RetentionStrategy rs = new EC2RetentionStrategy("-2", clock, now.toEpochMilli() - 1);
        checkRetentionStrategy(rs, computers.get(0));

        computers = Arrays.stream(r.jenkins.getComputers())
                .filter(EC2Computer.class::isInstance)
                .map(computer -> (EC2Computer) computer)
                .toList();

        // Should have 1 agents after check
        assertEquals(1, computers.size());
        assertEquals(1, AmazonEC2FactoryMockImpl.instances.size());
    }

    private static void checkRetentionStrategy(EC2RetentionStrategy rs, EC2Computer c) throws InterruptedException {
        rs.check(c);
        EC2AbstractSlave node = c.getNode();
        assertTrue(node.terminateScheduled.await(10, TimeUnit.SECONDS));
    }
}
