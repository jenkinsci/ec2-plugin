/*
 * The MIT License
 *
 * Copyright (c) 2004-, Kohsuke Kawaguchi, Sun Microsystems, Inc., and a number of other of contributors
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy of this software and associated
 * documentation files (the "Software"), to deal in the Software without restriction, including without limitation the
 * rights to use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies of the Software, and to
 * permit persons to whom the Software is furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all copies or substantial portions of the
 * Software.
 *
 * THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE
 * WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR
 * COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR
 * OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
 */
package hudson.plugins.ec2;

import com.cloudbees.jenkins.plugins.awscredentials.AWSCredentialsImpl;
import com.cloudbees.jenkins.plugins.awscredentials.AmazonWebServicesCredentials;
import com.cloudbees.jenkins.plugins.sshcredentials.SSHUserPrivateKey;
import com.cloudbees.jenkins.plugins.sshcredentials.impl.BasicSSHUserPrivateKey;
import com.cloudbees.plugins.credentials.Credentials;
import com.cloudbees.plugins.credentials.CredentialsMatchers;
import com.cloudbees.plugins.credentials.CredentialsProvider;
import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.CredentialsStore;
import com.cloudbees.plugins.credentials.SystemCredentialsProvider;
import com.cloudbees.plugins.credentials.common.AbstractIdCredentialsListBoxModel;
import com.cloudbees.plugins.credentials.common.StandardListBoxModel;
import com.cloudbees.plugins.credentials.domains.Domain;
import com.google.common.annotations.VisibleForTesting;
import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.ProxyConfiguration;
import hudson.Util;
import hudson.model.Computer;
import hudson.model.Descriptor;
import hudson.model.Failure;
import hudson.model.ItemGroup;
import hudson.model.Label;
import hudson.model.Node;
import hudson.model.PeriodicWork;
import hudson.model.TaskListener;
import hudson.plugins.ec2.util.AmazonEC2Factory;
import hudson.plugins.ec2.util.FIPS140Utils;
import hudson.plugins.ec2.util.KeyPair;
import hudson.security.ACL;
import hudson.slaves.Cloud;
import hudson.slaves.NodeProvisioner.PlannedNode;
import hudson.util.FormApply;
import hudson.util.FormValidation;
import hudson.util.HttpResponses;
import hudson.util.ListBoxModel;
import hudson.util.Secret;
import hudson.util.StreamTaskListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletResponse;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintStream;
import java.io.StringReader;
import java.io.StringWriter;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;
import java.util.regex.Pattern;
import jenkins.model.Jenkins;
import jenkins.model.JenkinsLocationConfiguration;
import jenkins.security.stapler.StaplerNotDispatchable;
import jenkins.util.Timer;
import net.sf.json.JSONObject;
import org.jenkinsci.Symbol;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;
import org.kohsuke.stapler.AncestorInPath;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.HttpResponse;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.StaplerRequest2;
import org.kohsuke.stapler.StaplerResponse2;
import org.kohsuke.stapler.interceptor.RequirePOST;
import org.kohsuke.stapler.verb.POST;
import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.auth.credentials.InstanceProfileCredentialsProvider;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.auth.signer.Aws4Signer;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.core.client.config.ClientOverrideConfiguration;
import software.amazon.awssdk.core.client.config.SdkAdvancedClientOption;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.core.retry.RetryPolicy;
import software.amazon.awssdk.core.retry.RetryPolicyContext;
import software.amazon.awssdk.core.retry.conditions.AndRetryCondition;
import software.amazon.awssdk.core.retry.conditions.RetryCondition;
import software.amazon.awssdk.http.SdkHttpClient;
import software.amazon.awssdk.http.apache.ApacheHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.regions.RegionMetadata;
import software.amazon.awssdk.regions.ServiceEndpointKey;
import software.amazon.awssdk.regions.ServiceMetadata;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.DescribeInstancesRequest;
import software.amazon.awssdk.services.ec2.model.DescribeInstancesResponse;
import software.amazon.awssdk.services.ec2.model.DescribeRegionsResponse;
import software.amazon.awssdk.services.ec2.model.DescribeSpotInstanceRequestsRequest;
import software.amazon.awssdk.services.ec2.model.DescribeSpotInstanceRequestsResponse;
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.ec2.model.InstanceStateName;
import software.amazon.awssdk.services.ec2.model.InstanceType;
import software.amazon.awssdk.services.ec2.model.KeyPairInfo;
import software.amazon.awssdk.services.ec2.model.Reservation;
import software.amazon.awssdk.services.ec2.model.SpotInstanceRequest;
import software.amazon.awssdk.services.ec2.model.SpotInstanceState;
import software.amazon.awssdk.services.ec2.model.Tag;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.StsClientBuilder;
import software.amazon.awssdk.services.sts.auth.StsAssumeRoleCredentialsProvider;
import software.amazon.awssdk.services.sts.model.AssumeRoleRequest;

/**
 * Hudson's view of EC2.
 *
 * @author Kohsuke Kawaguchi
 */
public class EC2Cloud extends Cloud {

    private static final Logger LOGGER = Logger.getLogger(EC2Cloud.class.getName());

    public static final String DEFAULT_EC2_HOST = "us-east-1";

    public static final String EC2_SLAVE_TYPE_SPOT = "spot";

    public static final String EC2_SLAVE_TYPE_DEMAND = "demand";

    public static final String EC2_REQUEST_EXPIRED_ERROR_CODE = "RequestExpired";

    private static final SimpleFormatter sf = new SimpleFormatter();

    // if this system property is defined and its value points to a valid ssh private key on disk
    // then this will be used instead of any configured ssh credential
    public static final String SSH_PRIVATE_KEY_FILEPATH = EC2Cloud.class.getName() + ".sshPrivateKeyFilePath";

    private transient ReentrantLock slaveCountingLock = new ReentrantLock();

    /** TTL for instance count cache (ms). Avoids repeated EC2 API calls during provisioning. */
    private static final long INSTANCE_COUNT_CACHE_TTL_MS = Long.getLong("jenkins.ec2.instanceCountCacheTtlMs", 30_000);

    private volatile long instanceCountCacheTimestamp;
    private volatile int cachedTotalSlaves = -1;
    private transient ConcurrentHashMap<String, Integer> cachedTemplateSlaves = new ConcurrentHashMap<>();

    /**
     * How long a launched instance keeps counting against the caps while EC2 has not reported it.
     * Long enough for describe-instances and describe-spot-instance-requests to catch up, short
     * enough that an instance which never appears stops blocking provisioning.
     */
    private static final long IN_FLIGHT_INSTANCE_TTL_MS =
            Long.getLong("jenkins.ec2.inFlightInstanceTtlMs", TimeUnit.MINUTES.toMillis(2));

    private transient ConcurrentHashMap<String, InFlightInstance> inFlightInstances = new ConcurrentHashMap<>();
    private transient volatile Set<String> lastCountedInstanceIds = Collections.emptySet();

    private transient Set<CapacityReservation> capacityReservations = ConcurrentHashMap.newKeySet();

    private transient Set<ProvisioningWalk> walksInProgress = ConcurrentHashMap.newKeySet();

    /**
     * Instances a walk has launched and not yet attached an agent to, by instance id and the time
     * the launch reported them.
     *
     * <p>Between the launch and the agent being attached an instance carries no agent, which is
     * also what an instance nobody wants looks like. Holding the ones a launch is still working on
     * keeps a request running alongside from taking them over.
     */
    private transient ConcurrentHashMap<String, Long> unattachedLaunches = new ConcurrentHashMap<>();

    /**
     * How long a planned node may stay unresolved before its capacity is handed back.
     *
     * <p>Long enough that a launch spreading a wide request over its zones is not cut off partway,
     * short enough that a launch which has stopped making progress does not go on standing for
     * demand it will never meet.
     */
    private static final long PLANNED_NODE_TIMEOUT_MS =
            Long.getLong("jenkins.ec2.plannedNodeTimeoutMs", TimeUnit.MINUTES.toMillis(2));

    /**
     * How long a no-delay request may keep walking its template group for the agents it is still
     * missing.
     *
     * <p>Tied to {@link #PLANNED_NODE_TIMEOUT_MS} because the planned nodes standing for those
     * agents are given up at that point: past it the provisioner has already taken the demand back
     * and is free to ask again, so a walk still running is launching instances nothing is waiting
     * for any more.
     */
    private static final long NO_DELAY_FALLBACK_BUDGET_MS =
            Long.getLong("jenkins.ec2.noDelayFallbackBudgetMs", PLANNED_NODE_TIMEOUT_MS);

    /**
     * How long the key pair resolved for this cloud is reused before being matched against EC2
     * again. Configurable via {@code jenkins.ec2.keyPairCacheTtlMs}.
     */
    private static final long KEY_PAIR_CACHE_TTL_MILLIS =
            Long.getLong("jenkins.ec2.keyPairCacheTtlMs", TimeUnit.MINUTES.toMillis(5));

    /**
     * The key pair every template here launches with. Transient: it is matched against EC2 again
     * after a restart, and is only held to keep a describe-key-pairs off the front of every launch.
     */
    private transient ExpiringValue<KeyPair> keyPairCache;

    /**
     * How long a call that counts instances may take, retries included, before it is abandoned.
     *
     * <p>The retry policy in {@link #createClientOverrideConfiguration()} allows sixteen attempts,
     * and the SDK backs off up to twenty seconds between them once EC2 starts throttling, which is
     * minutes of sleeping inside one call. The counting calls cannot afford that: they run while
     * {@link #slaveCountingLock} is held, so a throttled describe stops every template in the cloud
     * from checking its cap and looks from the outside as though provisioning has stopped. Giving
     * up and letting the next pass try again restores service far sooner than waiting out the
     * backoff, and a count is safe to abandon because it changes nothing.
     *
     * <p>Applied per request rather than to the client, so it never reaches a launch. Abandoning
     * {@code RunInstances} would strand whatever EC2 had already started.
     */
    private static final Duration COUNT_API_CALL_TIMEOUT =
            Duration.ofMillis(Long.getLong("jenkins.ec2.countApiCallTimeoutMs", TimeUnit.SECONDS.toMillis(60)));

    private static final ExecutorService PROVISIONING_EXECUTOR = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "EC2Cloud-provisioning");
        t.setDaemon(true);
        return t;
    });

    /**
     * How long a launch has to turn into an agent that is online before its node is taken away.
     *
     * <p>Matched to the grace orphan cleanup allows an instance to attach, so a node dropped here
     * leaves behind an instance that cleanup is already willing to reclaim.
     */
    private static final long LAUNCH_DEADLINE_MS =
            Long.getLong("jenkins.ec2.launchDeadlineMs", TimeUnit.MINUTES.toMillis(10));

    private static final long ONLINE_POLL_INTERVAL_MS = 5000;

    private static final long SCHEDULE_MAINTENANCE_DELAY_MS =
            Long.getLong("jenkins.ec2.scheduleMaintenanceDelayMs", 1000);

    static void scheduleQueueMaintenance() {
        Timer.get()
                .schedule(
                        () -> {
                            Jenkins j = Jenkins.getInstanceOrNull();
                            if (j != null) {
                                j.getQueue().scheduleMaintenance();
                            }
                        },
                        SCHEDULE_MAINTENANCE_DELAY_MS,
                        TimeUnit.MILLISECONDS);
    }

    private final boolean useInstanceProfileForCredentials;

    private final String roleArn;

    private final String roleSessionName;

    /**
     * Id of the {@link AmazonWebServicesCredentials} used to connect to Amazon ECS
     */
    @CheckForNull
    private String credentialsId;

    @CheckForNull
    @Deprecated
    private transient String accessId;

    @CheckForNull
    @Deprecated
    private transient Secret secretKey;

    @CheckForNull
    @Deprecated
    private transient EC2PrivateKey privateKey;

    @CheckForNull
    private String sshKeysCredentialsId;

    /**
     * Upper bound on how many instances we may provision.
     */
    private final int instanceCap;

    private static final Object TEMPLATES_LOCK = new Object();

    private volatile List<? extends SlaveTemplate> templates;

    private transient KeyPair usableKeyPair;

    /**
     * Represents the region. Can be null for backward compatibility reasons.
     */
    private String region;

    private String altEC2Endpoint;

    private boolean noDelayProvisioning;

    /**
     * Whether templates matching the same label are rotated instead of being tried in configured
     * order. Default {@code false} so existing installations keep their template ordering.
     */
    private boolean roundRobinTemplatesByLabel;

    /**
     * Whether the rotation treats a weight as a rank rather than as a share of the requests.
     * Default {@code false}, which keeps the proportional rotation weights have always meant.
     */
    private boolean saturateHighestWeightFirst;

    /**
     * Hot spare scaling rules, each owning the spare count for one label across every template
     * carrying it.
     */
    private List<HotSpareConfigByLabel> hotSpareConfigsByLabel = new ArrayList<>();

    private boolean cleanUpOrphanedNodes;

    private transient volatile Ec2Client connection;

    private transient LabelTemplateRotation rotation;

    @DataBoundConstructor
    public EC2Cloud(
            String name,
            boolean useInstanceProfileForCredentials,
            String credentialsId,
            String region,
            String privateKey,
            String sshKeysCredentialsId,
            String instanceCapStr,
            List<? extends SlaveTemplate> templates,
            String roleArn,
            String roleSessionName) {
        super(name);
        this.useInstanceProfileForCredentials = useInstanceProfileForCredentials;
        this.roleArn = roleArn;
        this.roleSessionName = roleSessionName;
        this.credentialsId = Util.fixEmpty(credentialsId);
        this.region = Util.fixEmpty(region);
        this.sshKeysCredentialsId = Util.fixEmpty(sshKeysCredentialsId);

        if (templates == null) {
            this.templates = Collections.emptyList();
        } else {
            this.templates = templates;
        }

        if (instanceCapStr == null || instanceCapStr.isEmpty()) {
            this.instanceCap = Integer.MAX_VALUE;
        } else {
            this.instanceCap = Integer.parseInt(instanceCapStr);
        }

        readResolve(); // set parents
    }

    @Deprecated
    public EC2Cloud(
            String name,
            boolean useInstanceProfileForCredentials,
            String credentialsId,
            String region,
            String privateKey,
            String instanceCapStr,
            List<? extends SlaveTemplate> templates,
            String roleArn,
            String roleSessionName) {
        this(
                name,
                useInstanceProfileForCredentials,
                credentialsId,
                region,
                privateKey,
                null,
                instanceCapStr,
                templates,
                roleArn,
                roleSessionName);
    }

    @Deprecated
    protected EC2Cloud(
            String id,
            boolean useInstanceProfileForCredentials,
            String credentialsId,
            String privateKey,
            String instanceCapStr,
            List<? extends SlaveTemplate> templates,
            String roleArn,
            String roleSessionName) {
        this(
                id,
                useInstanceProfileForCredentials,
                credentialsId,
                privateKey,
                null,
                null,
                instanceCapStr,
                templates,
                roleArn,
                roleSessionName);
    }

    /**
     * Resolves the key pair every template in this cloud launches with, reusing the answer given
     * recently.
     *
     * <p>Held per cloud rather than per template because the key is the cloud's: a request spread
     * over a group of templates was otherwise matching the same private key against
     * describe-key-pairs once per template, decoding the PEM twice each time, all of it in front of
     * the launches.
     *
     * @return the matching key pair, or {@code null} if EC2 holds no key with this fingerprint.
     */
    @CheckForNull
    KeyPair resolveKeyPair(Ec2Client ec2) throws IOException, SdkException {
        KeyPair cached = getKeyPairCache().get();
        if (cached != null) {
            return cached;
        }
        EC2PrivateKey ec2PrivateKey = resolvePrivateKey();
        if (ec2PrivateKey == null) {
            throw SdkException.builder()
                    .message("No keypair credential found. Please configure a credential in the Jenkins configuration.")
                    .build();
        }
        KeyPair keyPair = ec2PrivateKey.find(ec2);
        return keyPair == null ? null : getKeyPairCache().put(keyPair);
    }

    private synchronized ExpiringValue<KeyPair> getKeyPairCache() {
        if (keyPairCache == null) {
            keyPairCache = new ExpiringValue<>(KEY_PAIR_CACHE_TTL_MILLIS);
        }
        return keyPairCache;
    }

    @CheckForNull
    public EC2PrivateKey resolvePrivateKey() {
        if (!System.getProperty(SSH_PRIVATE_KEY_FILEPATH, "").isEmpty()) {
            LOGGER.fine(() -> "(resolvePrivateKey) secret key file configured, will load from disk");
            return EC2PrivateKey.fetchFromDisk();
        } else if (sshKeysCredentialsId != null) {
            LOGGER.fine(() -> "(resolvePrivateKey) Using jenkins ssh credential");
            SSHUserPrivateKey privateKeyCredential = getSshCredential(sshKeysCredentialsId, Jenkins.get());
            if (privateKeyCredential != null) {
                String privateKey = privateKeyCredential.getPrivateKey();
                FIPS140Utils.ensurePrivateKeyInFipsMode(privateKey);
                return new EC2PrivateKey(privateKey);
            }
        }
        return null;
    }

    /**
     * @deprecated Use public field "name" instead.
     */
    @Deprecated
    public String getCloudName() {
        return name;
    }

    public String getName() {
        return name;
    }

    public String getRegion() {
        if (region == null) {
            region = DEFAULT_EC2_HOST; // Backward compatibility
        }
        // Handles pre 1.14 region names that used the old AwsRegion enum, note we don't change
        // the region here to keep the meta-data compatible in the case of a downgrade (is that right?)
        if (region.indexOf('_') > 0) {
            return region.replace('_', '-').toLowerCase(Locale.ENGLISH);
        }
        return region;
    }

    @CheckForNull
    @Restricted(NoExternalUse.class)
    public static Region parseRegion(@CheckForNull final String input) {
        final String regionId = Util.fixEmpty(input);
        if (regionId == null) {
            return null;
        }
        return Region.regions().stream()
                .filter(r -> r.id().equals(regionId))
                .findFirst()
                .orElse(null);
    }

    @CheckForNull
    @Restricted(NoExternalUse.class)
    public static URI parseEndpoint(@CheckForNull String input) {
        final String endpoint = Util.fixEmpty(input);
        if (endpoint == null) {
            return null;
        }
        try {
            return new URI(endpoint);
        } catch (URISyntaxException e) {
            LOGGER.log(Level.WARNING, "The alternate EC2 endpoint is malformed ({0}).", endpoint);
            return null;
        }
    }

    @NonNull
    static Region getBootstrapRegion(@CheckForNull URI endpoint) {
        if (endpoint != null) {
            ServiceMetadata metadata = Ec2Client.serviceMetadata();
            for (Region region : metadata.regions()) {
                ServiceEndpointKey key =
                        ServiceEndpointKey.builder().region(region).build();
                if (endpoint.getHost() != null
                        && endpoint.getHost().equals(metadata.endpointFor(key).toString())) {
                    return region;
                }
            }
        }
        return Region.US_EAST_1;
    }

    public boolean isNoDelayProvisioning() {
        return noDelayProvisioning;
    }

    @DataBoundSetter
    public void setNoDelayProvisioning(boolean noDelayProvisioning) {
        this.noDelayProvisioning = noDelayProvisioning;
    }

    /**
     * @return whether templates matching the same label are treated as interchangeable hardware and
     *     rotated, honouring {@link SlaveTemplate#getHotSpareWeight()}. When disabled, templates are
     *     tried in configured order.
     */
    public boolean isRoundRobinTemplatesByLabel() {
        return roundRobinTemplatesByLabel;
    }

    @DataBoundSetter
    public void setRoundRobinTemplatesByLabel(boolean roundRobinTemplatesByLabel) {
        this.roundRobinTemplatesByLabel = roundRobinTemplatesByLabel;
    }

    /**
     * @return whether the rotation exhausts the templates carrying the highest
     *     {@link SlaveTemplate#getHotSpareWeight()} before it uses a lower one. When disabled, the
     *     weights are shares of the requests and every weight keeps receiving some of them.
     */
    public boolean isSaturateHighestWeightFirst() {
        return saturateHighestWeightFirst;
    }

    @DataBoundSetter
    public void setSaturateHighestWeightFirst(boolean saturateHighestWeightFirst) {
        this.saturateHighestWeightFirst = saturateHighestWeightFirst;
    }

    @NonNull
    public List<HotSpareConfigByLabel> getHotSpareConfigsByLabel() {
        return hotSpareConfigsByLabel == null ? Collections.emptyList() : hotSpareConfigsByLabel;
    }

    @DataBoundSetter
    public void setHotSpareConfigsByLabel(List<HotSpareConfigByLabel> hotSpareConfigsByLabel) {
        this.hotSpareConfigsByLabel = hotSpareConfigsByLabel == null ? new ArrayList<>() : hotSpareConfigsByLabel;
    }

    /**
     * @return the hot spare rule that applies to this computer, or {@code null} if none does. A
     *     computer matches a rule when the rule's label is carried by the computer's template, the
     *     same homogeneity test {@link #getTemplates(Label)} uses.
     */
    @CheckForNull
    public HotSpareConfigByLabel getHotSpareConfigFor(@NonNull EC2Computer computer) {
        return getHotSpareConfigFor(computer.getSlaveTemplate());
    }

    @CheckForNull
    HotSpareConfigByLabel getHotSpareConfigFor(@CheckForNull SlaveTemplate template) {
        if (template == null) {
            return null;
        }
        for (HotSpareConfigByLabel config : getHotSpareConfigsByLabel()) {
            if (config.matches(template)) {
                return config;
            }
        }
        return null;
    }

    /**
     * @return the hot spare rule whose policy governs a label, or {@code null} if none does. A rule
     *     governs a label when it covers a template that can serve it, which is what lets one rule
     *     set the policy for several labels while each of them scales on its own.
     */
    @CheckForNull
    public HotSpareConfigByLabel getHotSpareConfigForLabel(@NonNull Label label) {
        Collection<SlaveTemplate> serving = getTemplates(label);
        for (HotSpareConfigByLabel config : getHotSpareConfigsByLabel()) {
            if (serving.stream().anyMatch(config::matches)) {
                return config;
            }
        }
        return null;
    }

    /**
     * @return the idle timeout configured for a label, or {@code null} if no rule covers it.
     */
    @CheckForNull
    public Integer getIdleTerminationForLabel(@NonNull String label) {
        for (HotSpareConfigByLabel config : getHotSpareConfigsByLabel()) {
            if (label.equals(config.getLabel())) {
                return config.getIdleTimeoutMinutes();
            }
        }
        return null;
    }

    /**
     * Idle termination for a computer as governed by a matching hot spare rule.
     *
     * <p>The rule wins by default. A template only takes precedence when the rule opts in to it
     * <em>and</em> the template sets an idle termination time of its own: without that second
     * condition every default template would beat the rule with its own unset value.
     *
     * @return the effective idle termination in minutes, or {@code null} to keep the value the
     *     retention strategy was configured with.
     */
    @CheckForNull
    public Integer resolveIdleTerminationMinutes(@NonNull EC2Computer computer) {
        HotSpareConfigByLabel config = getHotSpareConfigFor(computer);
        if (config == null) {
            return null;
        }
        SlaveTemplate template = computer.getSlaveTemplate();
        if (config.isAllowTemplateIdleTimeoutOverride() && hasExplicitIdleTermination(template)) {
            return null;
        }
        return config.getIdleTimeoutMinutes();
    }

    /**
     * Grace period for a computer, resolved the same way as the idle termination time.
     *
     * @return the effective grace period in minutes; 0 means no grace period.
     */
    public int resolveGracePeriodMinutes(@NonNull EC2Computer computer) {
        SlaveTemplate template = computer.getSlaveTemplate();
        int templateGrace = template == null ? 0 : template.getGracePeriodMinutes();
        HotSpareConfigByLabel config = getHotSpareConfigFor(computer);
        if (config == null) {
            return templateGrace;
        }
        if (config.isAllowTemplateGracePeriodOverride() && templateGrace != 0) {
            return templateGrace;
        }
        return config.getGracePeriodMinutes();
    }

    /**
     * Whether grace-period expiry discards the agent rather than starting its idle clock. A plain
     * boolean cannot express "unset", so this flag travels with whichever grace period won rather
     * than having a precedence rule of its own.
     */
    public boolean resolveDiscardAfterGracePeriod(@NonNull EC2Computer computer) {
        SlaveTemplate template = computer.getSlaveTemplate();
        boolean templateDiscard = template == null || template.isDiscardAfterGracePeriod();
        int templateGrace = template == null ? 0 : template.getGracePeriodMinutes();
        HotSpareConfigByLabel config = getHotSpareConfigFor(computer);
        if (config == null) {
            return templateDiscard;
        }
        if (config.isAllowTemplateGracePeriodOverride() && templateGrace != 0) {
            return templateDiscard;
        }
        return config.isDiscardAfterGracePeriod();
    }

    /**
     * @return whether the template sets an idle termination time of its own. The field is a string,
     *     so blank means unset, which is the tri-state the override checkbox needs.
     */
    private static boolean hasExplicitIdleTermination(@CheckForNull SlaveTemplate template) {
        return template != null && Util.fixEmptyAndTrim(template.getidleTerminationMinutes()) != null;
    }

    /**
     * @return the rotation state for this cloud's labels. Transient, so it is recreated after a
     *     restart or a configuration reload.
     */
    synchronized LabelTemplateRotation getRotation() {
        if (rotation == null) {
            rotation =
                    new LabelTemplateRotation(this::isRoundRobinTemplatesByLabel, this::isSaturateHighestWeightFirst);
        }
        return rotation;
    }

    public boolean isCleanUpOrphanedNodes() {
        return cleanUpOrphanedNodes;
    }

    @DataBoundSetter
    public void setCleanUpOrphanedNodes(boolean cleanUpOrphanedNodes) {
        this.cleanUpOrphanedNodes = cleanUpOrphanedNodes;
    }

    public String getAltEC2Endpoint() {
        return altEC2Endpoint;
    }

    @DataBoundSetter
    public void setAltEC2Endpoint(String altEC2Endpoint) {
        this.altEC2Endpoint = altEC2Endpoint;
    }

    /**
     * Adds a template at the end of the list of templates.
     *
     * <p>The template may be renamed, where {@link #updateTemplate} refuses the name instead: a template without a
     * name gets one made from its description or AMI ID, characters that are not allowed in a name are replaced
     * with {@code -}, and a name that another template already has gets a suffix such as {@code -2}. Read the name
     * back with {@link SlaveTemplate#getName()} after adding the template.
     *
     * @param newTemplate the template
     * @throws Exception if another template has the description of the template
     */
    public void addTemplate(SlaveTemplate newTemplate) throws Exception {
        String newTemplateDescription = newTemplate.description;
        synchronized (TEMPLATES_LOCK) {
            if (getTemplateByDescription(newTemplateDescription) != null) {
                throw new Exception(
                        String.format("A SlaveTemplate with description %s already exists", newTemplateDescription));
            }
            List<SlaveTemplate> templatesHolder = new ArrayList<>(templates);
            templatesHolder.add(newTemplate);
            TemplateNames.assign(templatesHolder);
            newTemplate.parent = this;
            templates = templatesHolder;
        }
    }

    public void updateTemplate(SlaveTemplate newTemplate, String oldTemplateDescription) throws Exception {
        synchronized (TEMPLATES_LOCK) {
            Optional<? extends SlaveTemplate> optionalOldTemplate = templates.stream()
                    .filter(template -> Objects.equals(template.description, oldTemplateDescription))
                    .findFirst();
            if (optionalOldTemplate.isEmpty()) {
                throw new Exception(
                        String.format("A SlaveTemplate with description %s does not exist", oldTemplateDescription));
            }
            SlaveTemplate oldTemplate = optionalOldTemplate.get();
            newTemplate.setName(
                    newTemplate.getName() == null
                            ? oldTemplate.getName()
                            : checkTemplateName(newTemplate.getName(), oldTemplate));
            int oldTemplateIndex = templates.indexOf(oldTemplate);
            List<SlaveTemplate> templatesHolder = new ArrayList<>(templates);
            templatesHolder.set(oldTemplateIndex, newTemplate);
            newTemplate.parent = this;
            templates = templatesHolder;
        }
    }

    /**
     * Checks the name of a template that is added or renamed.
     *
     * @param name the name
     * @param template the template that is renamed, or {@code null} for a template that is added
     * @return the name, trimmed
     * @throws Failure if the name is not a good name, or another template has it
     */
    @NonNull
    String checkTemplateName(@CheckForNull String name, @CheckForNull SlaveTemplate template) throws Failure {
        String trimmed = Util.fixNull(name).trim();
        Jenkins.checkGoodName(trimmed);
        SlaveTemplate other = getTemplateByName(trimmed);
        if (other != null && other != template) {
            throw new Failure(Messages.EC2Cloud_TemplateNameNotUnique(trimmed));
        }
        return trimmed;
    }

    /**
     * Refuses a description that another template has, as agents find their template by its description.
     *
     * @param template the template that is changed, or {@code null} for a template that is added
     */
    private void checkTemplateDescription(@NonNull SlaveTemplate newTemplate, @CheckForNull SlaveTemplate template)
            throws Descriptor.FormException {
        String description = newTemplate.getDescription();
        if (description == null || (template != null && description.equals(template.getDescription()))) {
            return;
        }
        SlaveTemplate other = getTemplateByDescription(description);
        if (other != null && other != template) {
            throw new Descriptor.FormException(
                    Messages.EC2Cloud_TemplateDescriptionNotUnique(description), "description");
        }
    }

    /**
     * @return the description, or the description followed by -2, -3 and so on, that no template has
     */
    @NonNull
    String unusedDescription(@NonNull String description) {
        String candidate = description;
        for (int i = 2; getTemplateByDescription(candidate) != null; i++) {
            candidate = description + "-" + i;
        }
        return candidate;
    }

    /**
     * Adds a template, with a name and a description no other template has.
     */
    void addNamedTemplate(@NonNull SlaveTemplate template) throws Descriptor.FormException {
        synchronized (TEMPLATES_LOCK) {
            try {
                template.setName(checkTemplateName(template.getName(), null));
            } catch (Failure e) {
                throw new Descriptor.FormException(e.getMessage(), "name");
            }
            checkTemplateDescription(template, null);
            List<SlaveTemplate> templatesHolder = new ArrayList<>(templates);
            templatesHolder.add(template);
            template.parent = this;
            templates = templatesHolder;
        }
    }

    /**
     * Replaces a template with its new settings, in the same place in the list.
     *
     * @throws Descriptor.FormException if the template was removed meanwhile, or its new name is another template's
     */
    void replaceTemplate(@NonNull SlaveTemplate template, @NonNull SlaveTemplate newTemplate)
            throws Descriptor.FormException {
        synchronized (TEMPLATES_LOCK) {
            int index = templates.indexOf(template);
            if (index < 0) {
                throw new Descriptor.FormException(Messages.EC2Cloud_TemplateChangedMeanwhile(), "name");
            }
            try {
                newTemplate.setName(checkTemplateName(newTemplate.getName(), template));
            } catch (Failure e) {
                throw new Descriptor.FormException(e.getMessage(), "name");
            }
            checkTemplateDescription(newTemplate, template);
            List<SlaveTemplate> templatesHolder = new ArrayList<>(templates);
            templatesHolder.set(index, newTemplate);
            newTemplate.parent = this;
            templates = templatesHolder;
        }
    }

    void removeTemplate(@NonNull SlaveTemplate template) {
        synchronized (TEMPLATES_LOCK) {
            List<SlaveTemplate> templatesHolder = new ArrayList<>(templates);
            templatesHolder.remove(template);
            templates = templatesHolder;
        }
    }

    /**
     * Puts the templates in the order of the names given. Templates not named, such as ones added since the list
     * was shown, keep their order after the others.
     */
    void reorderTemplates(@NonNull List<String> names) {
        synchronized (TEMPLATES_LOCK) {
            List<SlaveTemplate> templatesHolder = new ArrayList<>(templates);
            templatesHolder.sort(Comparator.comparingInt(t -> {
                int index = names.indexOf(t.getName());
                return index < 0 ? names.size() : index;
            }));
            templates = templatesHolder;
        }
    }

    private void migratePrivateSshKeyToCredential(String privateKey) {
        // GET matching private key credential from Credential API if exists
        Optional<SSHUserPrivateKey> keyCredential = SystemCredentialsProvider.getInstance().getCredentials().stream()
                .filter(SSHUserPrivateKey.class::isInstance)
                .filter(cred ->
                        ((SSHUserPrivateKey) cred).getPrivateKey().trim().equals(privateKey.trim()))
                .map(cred -> (SSHUserPrivateKey) cred)
                .findFirst();

        if (keyCredential.isPresent()) {
            // SET this.sshKeysCredentialsId with the found credential
            sshKeysCredentialsId = keyCredential.get().getId();
        } else {
            // CREATE new credential
            String credsId = UUID.randomUUID().toString();

            SSHUserPrivateKey sshKeyCredentials = new BasicSSHUserPrivateKey(
                    CredentialsScope.SYSTEM,
                    credsId,
                    "key",
                    new BasicSSHUserPrivateKey.PrivateKeySource() {
                        @NonNull
                        @Override
                        public List<String> getPrivateKeys() {
                            return Collections.singletonList(privateKey.trim());
                        }
                    },
                    "",
                    "EC2 Cloud Private Key - " + getDisplayName());

            addNewGlobalCredential(sshKeyCredentials);

            sshKeysCredentialsId = credsId;
        }
    }

    protected Object readResolve() {
        this.slaveCountingLock = new ReentrantLock();
        if (this.cachedTemplateSlaves == null) {
            this.cachedTemplateSlaves = new ConcurrentHashMap<>();
        }
        if (this.inFlightInstances == null) {
            this.inFlightInstances = new ConcurrentHashMap<>();
        }
        if (this.lastCountedInstanceIds == null) {
            this.lastCountedInstanceIds = Collections.emptySet();
        }
        if (this.capacityReservations == null) {
            this.capacityReservations = ConcurrentHashMap.newKeySet();
        }
        if (this.walksInProgress == null) {
            this.walksInProgress = ConcurrentHashMap.newKeySet();
        }
        if (this.unattachedLaunches == null) {
            this.unattachedLaunches = new ConcurrentHashMap<>();
        }
        if (this.hotSpareConfigsByLabel == null) {
            this.hotSpareConfigsByLabel = new ArrayList<>();
        }

        TemplateNames.assign(templates);
        for (SlaveTemplate t : templates) {
            t.parent = this;
        }

        if (this.sshKeysCredentialsId == null && this.privateKey != null) {
            String privateKey = this.privateKey.getPrivateKey();
            FIPS140Utils.ensurePrivateKeyInFipsMode(privateKey);
            migratePrivateSshKeyToCredential(privateKey);
        }
        this.privateKey =
                null; // This enforces it not to be persisted and that CasC will never output privateKey on export

        if (this.accessId != null && this.secretKey != null && credentialsId == null) {
            String secretKeyEncryptedValue = this.secretKey.getEncryptedValue();
            // REPLACE this.accessId and this.secretId by a credential

            SystemCredentialsProvider systemCredentialsProvider = SystemCredentialsProvider.getInstance();

            // ITERATE ON EXISTING CREDS AND DON'T CREATE IF EXIST
            for (Credentials credentials : systemCredentialsProvider.getCredentials()) {
                if (credentials instanceof AmazonWebServicesCredentials awsCreds) {
                    AwsCredentials awsCredentials = awsCreds.resolveCredentials();
                    if (accessId.equals(awsCredentials.accessKeyId())
                            && Secret.toString(this.secretKey).equals(awsCredentials.secretAccessKey())) {

                        this.credentialsId = awsCreds.getId();
                        this.accessId = null;
                        this.secretKey = null;
                        return this;
                    }
                }
            }

            // CREATE
            String credsId = UUID.randomUUID().toString();
            addNewGlobalCredential(new AWSCredentialsImpl(
                    CredentialsScope.SYSTEM,
                    credsId,
                    this.accessId,
                    secretKeyEncryptedValue,
                    "EC2 Cloud - " + getDisplayName()));

            this.credentialsId = credsId;
            this.accessId = null;
            this.secretKey = null;

            // PROBLEM, GLOBAL STORE NOT FOUND
            LOGGER.log(
                    Level.WARNING,
                    "EC2 Plugin could not migrate credentials to the Jenkins Global Credentials Store, EC2 Plugin for cloud {0} must be manually reconfigured",
                    getDisplayName());
        }

        return this;
    }

    private void addNewGlobalCredential(Credentials credentials) {
        for (CredentialsStore credentialsStore : CredentialsProvider.lookupStores(Jenkins.get())) {

            if (credentialsStore instanceof SystemCredentialsProvider.StoreImpl) {

                try {
                    credentialsStore.addCredentials(Domain.global(), credentials);
                } catch (IOException e) {
                    this.credentialsId = null;
                    LOGGER.log(
                            Level.WARNING, "Exception converting legacy configuration to the new credentials API", e);
                }
            }
        }
    }

    public boolean isUseInstanceProfileForCredentials() {
        return useInstanceProfileForCredentials;
    }

    public String getRoleArn() {
        return roleArn;
    }

    public String getRoleSessionName() {
        return roleSessionName;
    }

    public String getCredentialsId() {
        return credentialsId;
    }

    @CheckForNull
    public String getSshKeysCredentialsId() {
        return sshKeysCredentialsId;
    }

    @Deprecated
    public EC2PrivateKey getPrivateKey() {
        return privateKey;
    }

    public String getInstanceCapStr() {
        if (instanceCap == Integer.MAX_VALUE) {
            return "";
        } else {
            return String.valueOf(instanceCap);
        }
    }

    public int getInstanceCap() {
        return instanceCap;
    }

    public List<SlaveTemplate> getTemplates() {
        return Collections.unmodifiableList(templates);
    }

    /**
     * @param template the description of a template
     * @return the first template with the description
     * @see #getTemplateByName(String)
     */
    @CheckForNull
    @StaplerNotDispatchable
    public SlaveTemplate getTemplate(String template) {
        return getTemplateByDescription(template);
    }

    /**
     * Serves the pages of the templates by their names, at {@code template/<name>/}.
     */
    @Override
    public Object getDynamic(String token, StaplerRequest2 req, StaplerResponse2 rsp) {
        if ("template".equals(token)) {
            return new TemplatesByName(this);
        }
        return super.getDynamic(token, req, rsp);
    }

    /**
     * The templates of a cloud, by their names.
     */
    @Restricted(NoExternalUse.class)
    public static final class TemplatesByName {
        private final EC2Cloud cloud;

        TemplatesByName(EC2Cloud cloud) {
            this.cloud = cloud;
        }

        public SlaveTemplate getDynamic(String name, StaplerRequest2 req, StaplerResponse2 rsp) {
            return cloud.getTemplateByName(name);
        }
    }

    @CheckForNull
    @StaplerNotDispatchable
    public SlaveTemplate getTemplateByName(String name) {
        for (SlaveTemplate t : templates) {
            if (Objects.equals(t.getName(), name)) {
                return t;
            }
        }
        return null;
    }

    /**
     * @return the first template with the description, as agents know their template by its description
     */
    @CheckForNull
    @StaplerNotDispatchable
    public SlaveTemplate getTemplateByDescription(String description) {
        for (SlaveTemplate t : templates) {
            if (t.description != null && t.description.equals(description)) {
                return t;
            }
        }
        return null;
    }

    public Descriptor<SlaveTemplate> getTemplateDescriptor() {
        return Jenkins.get().getDescriptorOrDie(SlaveTemplate.class);
    }

    /**
     * Adds a template from the dialog of the list of templates: a copy of the template chosen, or else a template
     * made with the form of a new template.
     */
    @POST
    public void doCreateTemplate(
            StaplerRequest2 req, StaplerResponse2 rsp, @QueryParameter String name, @QueryParameter String from)
            throws IOException, ServletException {
        Jenkins j = Jenkins.get();
        j.checkPermission(Jenkins.ADMINISTER);
        String checkedName = checkTemplateName(name, null);
        if (Util.fixEmpty(from) == null) {
            JSONObject instance = new JSONObject();
            instance.put("name", checkedName);
            instance.put("description", unusedDescription(checkedName));
            req.setAttribute("instance", instance);
            req.getView(this, "_newTemplate.jelly").forward(req, rsp);
            return;
        }
        SlaveTemplate source = getTemplateByName(from);
        if (source == null) {
            throw new Failure(Messages.EC2Cloud_NoSuchTemplate(from));
        }
        SlaveTemplate copy = (SlaveTemplate) Jenkins.XSTREAM2.fromXML(Jenkins.XSTREAM2.toXML(source));
        copy.setName(checkedName);
        copy.description = unusedDescription(checkedName);
        req.setAttribute("instance", copy);
        req.getView(this, "_newTemplate.jelly").forward(req, rsp);
    }

    @POST
    public HttpResponse doSubmitNewTemplate(StaplerRequest2 req)
            throws IOException, ServletException, Descriptor.FormException {
        Jenkins j = Jenkins.get();
        j.checkPermission(Jenkins.ADMINISTER);
        SlaveTemplate template = getTemplateDescriptor().newInstance(req, req.getSubmittedForm());
        addNamedTemplate(template);
        j.save();
        return FormApply.success("templates");
    }

    /**
     * Puts the templates in the order the list of templates sends, after templates were moved there. The order
     * matters, as the first template that matches a label is used, unless the cloud rotates templates.
     */
    @POST
    public HttpResponse doReorderTemplates(StaplerRequest2 req) throws IOException {
        Jenkins j = Jenkins.get();
        j.checkPermission(Jenkins.ADMINISTER);
        String[] names = req.getParameterValues("template");
        if (names != null) {
            reorderTemplates(Arrays.asList(names));
            j.save();
        }
        return HttpResponses.redirectTo("templates");
    }

    @Override
    public Cloud reconfigure(@NonNull StaplerRequest2 req, JSONObject form) throws Descriptor.FormException {
        EC2Cloud cloud = (EC2Cloud) super.reconfigure(req, form);
        List<SlaveTemplate> copies = new ArrayList<>();
        for (SlaveTemplate t : templates) {
            SlaveTemplate copy = (SlaveTemplate) Jenkins.XSTREAM2.fromXML(Jenkins.XSTREAM2.toXML(t));
            copy.parent = cloud;
            copies.add(copy);
        }
        cloud.templates = copies;
        return cloud;
    }

    /**
     * Gets {@link SlaveTemplate} that has the matching {@link Label}.
     */
    @Deprecated
    public SlaveTemplate getTemplate(Label label) {
        for (SlaveTemplate t : templates) {
            if (t.getMode() == Node.Mode.NORMAL) {
                if (label == null || label.matches(t.getLabelSet())) {
                    return t;
                }
            } else if (t.getMode() == Node.Mode.EXCLUSIVE) {
                if (label != null && label.matches(t.getLabelSet())) {
                    return t;
                }
            }
        }
        return null;
    }

    /**
     * Gets list of {@link SlaveTemplate} that matches {@link Label}.
     */
    public Collection<SlaveTemplate> getTemplates(Label label) {
        List<SlaveTemplate> matchingTemplates = new ArrayList<>();
        for (SlaveTemplate t : templates) {
            if (t.getMode() == Node.Mode.NORMAL) {
                if (label == null || label.matches(t.getLabelSet())) {
                    matchingTemplates.add(t);
                }
            } else if (t.getMode() == Node.Mode.EXCLUSIVE) {
                if (label != null && label.matches(t.getLabelSet())) {
                    matchingTemplates.add(t);
                }
            }
        }
        return matchingTemplates;
    }

    /**
     * Gets the {@link KeyPairInfo} used for the launch.
     */
    @CheckForNull
    public synchronized KeyPair getKeyPair() throws SdkException, IOException {
        if (usableKeyPair == null) {
            EC2PrivateKey ec2PrivateKey = this.resolvePrivateKey();
            if (ec2PrivateKey != null) {
                usableKeyPair = ec2PrivateKey.find(connect());
            }
        }
        return usableKeyPair;
    }

    /**
     * Debug command to attach to a running instance.
     */
    @RequirePOST
    public void doAttach(StaplerRequest2 req, StaplerResponse2 rsp, @QueryParameter String id)
            throws ServletException, IOException, SdkException {
        checkPermission(PROVISION);
        SlaveTemplate t = getTemplates().get(0);

        StringWriter sw = new StringWriter();
        StreamTaskListener listener = new StreamTaskListener(sw);
        EC2AbstractSlave node = t.attach(id, listener);
        Jenkins.get().addNode(node);

        rsp.sendRedirect2(req.getContextPath() + "/computer/" + node.getNodeName());
    }

    @RequirePOST
    public HttpResponse doProvision(@QueryParameter String template, @QueryParameter String templateName)
            throws ServletException, IOException {
        checkPermission(PROVISION);
        if (template == null && templateName == null) {
            throw HttpResponses.error(HttpServletResponse.SC_BAD_REQUEST, "The 'template' query parameter is missing");
        }
        SlaveTemplate t = templateName != null ? getTemplateByName(templateName) : getTemplate(template);
        if (t == null) {
            throw HttpResponses.error(
                    HttpServletResponse.SC_BAD_REQUEST,
                    "No such template: " + (templateName != null ? templateName : template));
        }

        final Jenkins jenkinsInstance = Jenkins.get();
        if (jenkinsInstance.isQuietingDown()) {
            throw HttpResponses.error(HttpServletResponse.SC_BAD_REQUEST, "Jenkins instance is quieting down");
        }
        if (jenkinsInstance.isTerminating()) {
            throw HttpResponses.error(HttpServletResponse.SC_BAD_REQUEST, "Jenkins instance is terminating");
        }
        try {
            List<EC2AbstractSlave> nodes = getNewOrExistingAvailableSlave(t, 1, true);
            if (nodes == null || nodes.isEmpty()) {
                throw HttpResponses.error(
                        HttpServletResponse.SC_BAD_REQUEST,
                        "Cloud or AMI instance cap would be exceeded for: " + template);
            }

            // Reconnect a stopped instance, the ADD is invoking the connect only for the node creation
            Computer c = nodes.get(0).toComputer();
            if (nodes.get(0).getStopOnTerminate() && c != null) {
                PROVISIONING_EXECUTOR.execute(() -> {
                    try {
                        c.connect(false);
                    } catch (Exception e) {
                        LOGGER.log(Level.FINE, "Error connecting " + c.getName(), e);
                    }
                });
            }
            jenkinsInstance.addNode(nodes.get(0));

            return HttpResponses.redirectViaContextPath(
                    "/computer/" + nodes.get(0).getNodeName());
        } catch (SdkException e) {
            throw HttpResponses.error(HttpServletResponse.SC_INTERNAL_SERVER_ERROR, e);
        }
    }

    /**
     * Counts the number of instances in EC2 that can be used with the specified image and a template. Also removes any
     * nodes associated with canceled requests.
     *
     * @param template If left null, then all instances are counted.
     */
    private int countCurrentEC2Slaves(SlaveTemplate template) throws SdkException {
        String jenkinsServerUrl = JenkinsLocationConfiguration.get().getUrl();

        if (jenkinsServerUrl == null) {
            LOGGER.log(
                    Level.WARNING,
                    "No Jenkins server URL specified, it is strongly recommended to open /configure and set the server URL. "
                            + "Not having has disabled the per-controller instance cap counting (cf. https://github.com/jenkinsci/ec2-plugin/pull/310)");
        }

        LOGGER.log(
                Level.FINE,
                "Counting current agents: "
                        + (template != null
                                ? (" AMI: " + template.getAmi() + " TemplateDesc: " + template.description)
                                : " All AMIS")
                        + " Jenkins Server: " + jenkinsServerUrl);
        int n = 0;
        Set<String> instanceIds = new HashSet<>();
        String description = template != null ? template.description : null;
        Set<String> attachedInstanceIds = EC2OrphanedInstanceInventory.attachedInstanceIds(this);

        List<Filter> filters = getGenericFilters(jenkinsServerUrl, template);
        filters.add(Filter.builder()
                .name("instance-state-name")
                .values("running", "pending", "stopping")
                .build());
        DescribeInstancesRequest dir = DescribeInstancesRequest.builder()
                .filters(filters)
                .overrideConfiguration(o -> o.apiCallTimeout(COUNT_API_CALL_TIMEOUT))
                .build();
        DescribeInstancesResponse result = null;
        do {
            result = connect().describeInstances(dir);
            dir = DescribeInstancesRequest.builder()
                    .filters(filters)
                    .nextToken(result.nextToken())
                    .overrideConfiguration(o -> o.apiCallTimeout(COUNT_API_CALL_TIMEOUT))
                    .build();
            for (Reservation r : result.reservations()) {
                for (Instance i : r.instances()) {
                    if (isEc2ProvisionedAmiSlave(i.tags(), description)) {
                        /*
                         * An orphan nothing will ever adopt is not capacity. It holds no agent, it
                         * is too old to still be attaching, and no launch will take it over, so
                         * counting it would reserve room for work that can never run on it and
                         * would block provisioning until the cleanup pass gets round to it.
                         */
                        if (EC2OrphanedInstanceInventory.isUnusableOrphan(this, i, attachedInstanceIds)) {
                            LOGGER.log(
                                    Level.FINE,
                                    "Ignoring unusable orphaned instance for cap purposes: " + i.instanceId() + " AMI: "
                                            + i.imageId() + " Jenkins Server: " + jenkinsServerUrl);
                            continue;
                        }
                        LOGGER.log(
                                Level.FINE,
                                "Existing instance found: " + i.instanceId() + " AMI: " + i.imageId()
                                        + (template != null ? (" Template: " + description) : "") + " Jenkins Server: "
                                        + jenkinsServerUrl);
                        n++;
                        instanceIds.add(i.instanceId());
                    }
                }
            }
        } while (result.nextToken() != null);

        n += countCurrentEC2SpotSlaves(template, jenkinsServerUrl, instanceIds);

        observeCountedInstances(instanceIds, template == null ? null : templateCountKey(template), template == null);

        return n;
    }

    /**
     * Counts the number of EC2 Spot instances that can be used with the specified image and a template. Also removes any
     * nodes associated with canceled requests.
     *
     * @param template If left null, then all spot instances are counted.
     */
    private int countCurrentEC2SpotSlaves(SlaveTemplate template, String jenkinsServerUrl, Set<String> instanceIds)
            throws SdkException {
        int n = 0;
        String description = template != null ? template.description : null;
        List<SpotInstanceRequest> sirs = null;
        List<Filter> filters = getGenericFilters(jenkinsServerUrl, template);
        if (template != null) {
            filters.add(Filter.builder()
                    .name("launch.image-id")
                    .values(template.getAmi())
                    .build());
        }

        DescribeSpotInstanceRequestsRequest dsir = DescribeSpotInstanceRequestsRequest.builder()
                .filters(filters)
                .maxResults(100)
                .overrideConfiguration(o -> o.apiCallTimeout(COUNT_API_CALL_TIMEOUT))
                .build();
        Set<SpotInstanceRequest> sirSet = new HashSet<>();
        DescribeSpotInstanceRequestsResponse sirResp = null;

        do {
            sirResp = connect().describeSpotInstanceRequests(dsir);
            sirs = sirResp.spotInstanceRequests();
            dsir = DescribeSpotInstanceRequestsRequest.builder()
                    .filters(filters)
                    .maxResults(100)
                    .nextToken(sirResp.nextToken())
                    .overrideConfiguration(o -> o.apiCallTimeout(COUNT_API_CALL_TIMEOUT))
                    .build();

            if (sirs != null) {
                for (SpotInstanceRequest sir : sirs) {
                    sirSet.add(sir);
                    if (sir.state() == SpotInstanceState.OPEN || sir.state() == SpotInstanceState.ACTIVE) {
                        if (sir.instanceId() != null && instanceIds.contains(sir.instanceId())) {
                            continue;
                        }

                        if (isEc2ProvisionedAmiSlave(sir.tags(), description)) {
                            LOGGER.log(
                                    Level.FINE,
                                    "Spot instance request found: " + sir.spotInstanceRequestId() + " AMI: "
                                            + sir.instanceId() + " state: " + sir.state() + " status: "
                                            + sir.status());

                            n++;
                            if (sir.instanceId() != null) {
                                instanceIds.add(sir.instanceId());
                            }
                        }
                    } else {
                        // Cancelled or otherwise dead
                        for (Node node : Jenkins.get().getNodes()) {
                            try {
                                if (!(node instanceof EC2SpotSlave ec2Slave)) {
                                    continue;
                                }
                                if (ec2Slave.getSpotInstanceRequestId().equals(sir.spotInstanceRequestId())) {
                                    LOGGER.log(
                                            Level.INFO,
                                            "Removing dead request: " + sir.spotInstanceRequestId() + " AMI: "
                                                    + sir.instanceId() + " state: " + sir.state() + " status: "
                                                    + sir.status());
                                    Jenkins.get().removeNode(node);
                                    break;
                                }
                            } catch (IOException e) {
                                LOGGER.log(
                                        Level.WARNING,
                                        "Failed to remove node for dead request: " + sir.spotInstanceRequestId()
                                                + " AMI: " + sir.instanceId() + " state: " + sir.state()
                                                + " status: " + sir.status(),
                                        e);
                            }
                        }
                    }
                }
            }
        } while (sirResp.nextToken() != null);
        n += countJenkinsNodeSpotInstancesWithoutRequests(template, sirSet, instanceIds);
        return n;
    }

    // Count nodes where the spot request does not yet exist (sometimes it takes time for the request to appear
    // in the EC2 API)
    private int countJenkinsNodeSpotInstancesWithoutRequests(
            SlaveTemplate template, Set<SpotInstanceRequest> sirSet, Set<String> instanceIds) throws SdkException {
        int n = 0;
        for (Node node : Jenkins.get().getNodes()) {
            if (!(node instanceof EC2SpotSlave ec2Slave)) {
                continue;
            }
            SpotInstanceRequest sir = ec2Slave.getSpotRequest();

            if (sir == null) {
                LOGGER.log(Level.FINE, "Found spot node without request: " + ec2Slave.getSpotInstanceRequestId());
                n++;
                continue;
            }

            if (sirSet.contains(sir)) {
                continue;
            }

            sirSet.add(sir);

            if (sir.state() == SpotInstanceState.OPEN || sir.state() == SpotInstanceState.ACTIVE) {
                if (template != null) {
                    List<Tag> instanceTags = sir.tags();
                    for (Tag tag : instanceTags) {
                        if (Objects.equals(tag.key(), EC2Tag.TAG_NAME_JENKINS_SLAVE_TYPE)
                                && Objects.equals(
                                        tag.value(), getSlaveTypeTagValue(EC2_SLAVE_TYPE_SPOT, template.description))
                                && sir.launchSpecification().imageId().equals(template.getAmi())) {

                            if (sir.instanceId() != null && instanceIds.contains(sir.instanceId())) {
                                continue;
                            }

                            LOGGER.log(
                                    Level.FINE,
                                    "Spot instance request found (from node): " + sir.spotInstanceRequestId()
                                            + " AMI: " + sir.instanceId() + " state: " + sir.state() + " status: "
                                            + sir.status());
                            n++;

                            if (sir.instanceId() != null) {
                                instanceIds.add(sir.instanceId());
                            }
                        }
                    }
                }
            }
        }
        return n;
    }

    private List<Filter> getGenericFilters(String jenkinsServerUrl, SlaveTemplate template) {
        List<Filter> filters = new ArrayList<>();
        filters.add(Filter.builder()
                .name("tag-key")
                .values(EC2Tag.TAG_NAME_JENKINS_SLAVE_TYPE)
                .build());
        if (jenkinsServerUrl != null) {
            // The instances must match the jenkins server url
            filters.add(Filter.builder()
                    .name("tag:" + EC2Tag.TAG_NAME_JENKINS_SERVER_URL)
                    .values(jenkinsServerUrl)
                    .build());
        } else {
            filters.add(Filter.builder()
                    .name("tag-key")
                    .values(EC2Tag.TAG_NAME_JENKINS_SERVER_URL)
                    .build());
        }

        if (template != null) {
            List<EC2Tag> tags = template.getTags();
            if (tags != null) {
                for (EC2Tag tag : tags) {
                    if (tag.getName() != null && tag.getValue() != null) {
                        filters.add(Filter.builder()
                                .name("tag:" + tag.getName())
                                .values(tag.getValue())
                                .build());
                    }
                }
            }
        }
        return filters;
    }

    private boolean isEc2ProvisionedAmiSlave(List<Tag> tags, String description) {
        for (Tag tag : tags) {
            if (Objects.equals(tag.key(), EC2Tag.TAG_NAME_JENKINS_SLAVE_TYPE)) {
                if (description == null) {
                    return true;
                } else if (Objects.equals(tag.value(), EC2Cloud.EC2_SLAVE_TYPE_DEMAND)
                        || Objects.equals(tag.value(), EC2Cloud.EC2_SLAVE_TYPE_SPOT)) {
                    // To handle cases where description is null and also upgrade cases for existing agent nodes.
                    return true;
                } else if (Objects.equals(
                                tag.value(), getSlaveTypeTagValue(EC2Cloud.EC2_SLAVE_TYPE_DEMAND, description))
                        || Objects.equals(
                                tag.value(), getSlaveTypeTagValue(EC2Cloud.EC2_SLAVE_TYPE_SPOT, description))) {
                    return true;
                } else {
                    return false;
                }
            }
        }
        return false;
    }

    /**
     * Returns the maximum number of possible agents that can be created.
     * Uses cached instance counts when fresh (within TTL) to avoid repeated EC2 API calls.
     *
     * <p>Instances this cloud has launched but EC2 has not reported yet are counted on top of
     * whatever EC2 says, so a request that arrives before the launch is visible still sees the caps
     * as full. Without that, two requests a moment apart both pass the same cap: the second reads
     * either the cached count or an EC2 answer that does not include the first launch yet.
     *
     * @see <a href="https://github.com/jenkinsci/ec2-plugin/issues/2030">ec2-plugin issue 2030</a>
     */
    private int getPossibleNewSlavesCount(SlaveTemplate template) throws SdkException {
        long now = System.currentTimeMillis();
        String templateKey = templateCountKey(template);

        if (now - instanceCountCacheTimestamp < INSTANCE_COUNT_CACHE_TTL_MS) {
            int total = cachedTotalSlaves;
            Integer templateCount = cachedTemplateSlaves.get(templateKey);
            if (total >= 0 && templateCount != null && templateCount >= 0) {
                int availableTotalSlaves = instanceCap - total - countInFlight(null);
                int availableAmiSlaves = template.getInstanceCap() - templateCount - countInFlight(templateKey);
                return Math.min(availableAmiSlaves, availableTotalSlaves);
            }
        }

        int estimatedTotalSlaves = countCurrentEC2Slaves(null);
        int estimatedAmiSlaves = countCurrentEC2Slaves(template);

        instanceCountCacheTimestamp = now;
        cachedTotalSlaves = estimatedTotalSlaves;
        cachedTemplateSlaves.put(templateKey, estimatedAmiSlaves);

        int availableTotalSlaves = instanceCap - estimatedTotalSlaves - countInFlight(null);
        int availableAmiSlaves = template.getInstanceCap() - estimatedAmiSlaves - countInFlight(templateKey);
        LOGGER.log(
                Level.FINE,
                "Available Total Agents: " + availableTotalSlaves + " Available AMI agents: " + availableAmiSlaves
                        + " AMI: " + template.getAmi() + " TemplateDesc: " + template.description);

        return Math.min(availableAmiSlaves, availableTotalSlaves);
    }

    private static String templateCountKey(SlaveTemplate template) {
        return Objects.toString(template.description, "") + ":" + template.getAmi();
    }

    /**
     * Records instances that have just been launched so they count against the caps until EC2
     * reports them. Called before the reservation covering the launch is released, so the next
     * request to reach the cap check sees them without a gap in between.
     *
     * <p>An instance the last count already reported is not recorded: reusing an orphaned or
     * stopped instance is not a new launch, and counting it twice would understate the headroom.
     */
    private void recordInFlight(SlaveTemplate template, @CheckForNull List<EC2AbstractSlave> slaves) {
        if (slaves == null || slaves.isEmpty()) {
            return;
        }
        String templateKey = templateCountKey(template);
        long now = System.currentTimeMillis();
        for (EC2AbstractSlave slave : slaves) {
            String instanceId = slave.getInstanceId();
            if (instanceId != null && !instanceId.isBlank() && !lastCountedInstanceIds.contains(instanceId)) {
                inFlightInstances.put(instanceId, new InFlightInstance(templateKey, now));
            }
        }
    }

    /**
     * Drops the in-flight records EC2 has caught up with, so they are not counted twice.
     *
     * <p>A count refreshes the cloud-wide total and at most one template's, so an instance is only
     * let go once the count that reported it was for its own template. A cloud-wide count reports
     * instances of every template, but it only writes back the count of the one it was asked about;
     * releasing the rest would leave them counted by neither their template's cached count nor this
     * map, and the next request would read that template as emptier than it is and launch past its
     * cap.
     *
     * @param countedInstanceIds the instances the count just returned.
     * @param countedTemplateKey the template whose cached count this refreshes, or {@code null} for
     *     a count that was not for a single template.
     * @param wasCloudWideCount whether the count covered every template, which is the only case
     *     where the absence of an instance means EC2 really has not reported it yet.
     */
    private void observeCountedInstances(
            Set<String> countedInstanceIds, @CheckForNull String countedTemplateKey, boolean wasCloudWideCount) {
        if (wasCloudWideCount) {
            lastCountedInstanceIds = Set.copyOf(countedInstanceIds);
        }
        for (String countedInstanceId : countedInstanceIds) {
            InFlightInstance inFlight = inFlightInstances.get(countedInstanceId);
            if (inFlight == null) {
                continue;
            }
            if (inFlight.templateId.equals(countedTemplateKey)) {
                inFlightInstances.remove(countedInstanceId);
            } else if (wasCloudWideCount) {
                inFlight.countedCloudWide = true;
            }
        }
    }

    /**
     * @param templateKey the template to count for, or {@code null} for every template.
     * @return how many launched instances EC2 has not reported yet, plus the slots claimed by
     *     launches still in progress. Records older than {@link #IN_FLIGHT_INSTANCE_TTL_MS} are
     *     discarded: by then the instance is either counted by EC2 or gone, and holding on to it
     *     would understate the headroom forever. Reservations are swept on the same deadline, which
     *     only matters if the thread holding one died, since a launch releases its own.
     */
    private int countInFlight(@CheckForNull String templateKey) {
        long cutoff = System.currentTimeMillis() - IN_FLIGHT_INSTANCE_TTL_MS;
        inFlightInstances.values().removeIf(inFlight -> inFlight.launchedAtMillis < cutoff);
        capacityReservations.removeIf(reservation -> reservation.reservedAtMillis < cutoff);
        if (templateKey == null) {
            return (int) inFlightInstances.values().stream()
                            .filter(inFlight -> !inFlight.countedCloudWide)
                            .count()
                    + capacityReservations.stream()
                            .mapToInt(reservation -> reservation.count)
                            .sum();
        }
        return (int) inFlightInstances.values().stream()
                        .filter(inFlight -> templateKey.equals(inFlight.templateId))
                        .count()
                + capacityReservations.stream()
                        .filter(reservation -> templateKey.equals(reservation.templateId))
                        .mapToInt(reservation -> reservation.count)
                        .sum();
    }

    /**
     * Claims up to {@code number} of a template's remaining capacity for a launch that is about to
     * start.
     *
     * <p>The claim is what allows the launch itself to run without {@link #slaveCountingLock} held.
     * A launch is not a quick operation: it walks the subnets of the template, and each attempt is
     * an EC2 API call that may be retried. Holding the lock across all of that stops every other
     * template in the cloud from so much as checking its cap, so one slow launch stalls the rest.
     * Counting the claim against the caps from the moment it is made preserves what the lock was
     * there for, which is that two requests cannot both spend the same headroom.
     *
     * @return the reservation, which the caller must pass to {@link #releaseCapacity}, or
     *     {@code null} if the template has no capacity left.
     */
    @CheckForNull
    private CapacityReservation reserveCapacity(SlaveTemplate template, int number) throws SdkException {
        slaveCountingLock.lock();
        try {
            int possibleSlavesCount = getPossibleNewSlavesCount(template);
            if (possibleSlavesCount <= 0) {
                /*
                 * Out of capacity is the point at which orphans stop being merely wasteful and
                 * start being the reason work is not scheduled, so sweep now rather than waiting
                 * for the hourly pass. Returns immediately; the sweep runs off this thread because
                 * this one holds the counting lock.
                 */
                EC2CleanupOrphanedNodes.requestCleanup(this);
                return null;
            }
            CapacityReservation reservation = new CapacityReservation(
                    templateCountKey(template), Math.min(number, possibleSlavesCount), System.currentTimeMillis());
            capacityReservations.add(reservation);
            return reservation;
        } finally {
            slaveCountingLock.unlock();
        }
    }

    /**
     * @return whether this cloud has a launch it cannot yet see the result of: an instance EC2 has
     *     not reported, capacity claimed by a launch still running, or agents on order for a label
     *     by a walk that has not finished. Lets orphan cleanup tell a cloud that is genuinely idle
     *     from one that is midway through provisioning.
     */
    @Restricted(NoExternalUse.class)
    public boolean hasLaunchesInProgress() {
        expireStaleWalks();
        return countInFlight(null) > 0 || !walksInProgress.isEmpty();
    }

    /**
     * Drops a claim once the launch it covered has finished.
     *
     * <p>The instances the launch produced are recorded as in flight before this is called, so the
     * capacity stays accounted for throughout. The two overlap briefly, which overstates the load
     * rather than understating it, and that is the right way round: the alternative is a window
     * where a concurrent request sees headroom that is already spent.
     */
    private void releaseCapacity(@NonNull CapacityReservation reservation) {
        capacityReservations.remove(reservation);
    }

    private static final class InFlightInstance {

        /** The description and AMI of the template that launched it, from {@link #templateCountKey}. */
        private final String templateId;

        private final long launchedAtMillis;

        /**
         * Whether the cloud-wide count has reported it, which happens before its own template's
         * count does when the launch that follows is for a different template. Until that template
         * is counted too the instance is still held here on its behalf, so it has to stop counting
         * against the cloud-wide cap on its own or it would be counted there twice.
         */
        private volatile boolean countedCloudWide;

        InFlightInstance(String templateId, long launchedAtMillis) {
            this.templateId = templateId;
            this.launchedAtMillis = launchedAtMillis;
        }
    }

    /** Capacity spoken for by a launch that has started but not yet reported its instances. */
    private static final class CapacityReservation {

        /** The description and AMI of the template launching, from {@link #templateCountKey}. */
        private final String templateId;

        private final int count;

        private final long reservedAtMillis;

        CapacityReservation(String templateId, int count, long reservedAtMillis) {
            this.templateId = templateId;
            this.count = count;
            this.reservedAtMillis = reservedAtMillis;
        }
    }

    private void invalidateInstanceCountCache() {
        instanceCountCacheTimestamp = 0;
        cachedTotalSlaves = -1;
        cachedTemplateSlaves.clear();
    }

    /**
     * @return how many more instances a template may launch before it, or the cloud, reaches its
     *     instance cap. Never negative, and 0 means the template must be skipped.
     */
    public int getAvailableCapacity(@NonNull SlaveTemplate template) {
        slaveCountingLock.lock();
        try {
            return Math.max(0, getPossibleNewSlavesCount(template));
        } catch (SdkException e) {
            LOGGER.log(Level.WARNING, template + ". Exception checking capacity", e);
            return 0;
        } finally {
            slaveCountingLock.unlock();
        }
    }

    /**
     * Obtains a agent whose AMI matches the AMI of the given template, and that also has requiredLabel (if requiredLabel is non-null)
     * forceCreateNew specifies that the creation of a new agent is required. Otherwise, an existing matching agent may be re-used
     */
    private List<EC2AbstractSlave> getNewOrExistingAvailableSlave(SlaveTemplate t, int number, boolean forceCreateNew)
            throws IOException {
        CapacityReservation reservation = reserveCapacity(t, number);
        if (reservation == null) {
            LOGGER.log(Level.INFO, "{0}. Cannot provision - no capacity for instances", t);
            return null;
        }
        try {
            EnumSet<SlaveTemplate.ProvisionOptions> provisionOptions;
            if (forceCreateNew) {
                provisionOptions = EnumSet.of(SlaveTemplate.ProvisionOptions.FORCE_CREATE);
            } else {
                provisionOptions = EnumSet.of(SlaveTemplate.ProvisionOptions.ALLOW_CREATE);
            }

            if (reservation.count != number) {
                LOGGER.log(
                        Level.INFO,
                        String.format(
                                "%d nodes were requested for the template %s, "
                                        + "but because of instance cap only %d can be provisioned",
                                number, t, reservation.count));
            }

            List<EC2AbstractSlave> slaves = t.provision(reservation.count, provisionOptions);
            recordInFlight(t, slaves);
            return slaves;
        } finally {
            releaseCapacity(reservation);
        }
    }

    @Override
    public Collection<PlannedNode> provision(final Label label, int excessWorkload) {
        final Collection<SlaveTemplate> matchingTemplates = getTemplates(label);

        Jenkins jenkinsInstance = Jenkins.get();
        if (jenkinsInstance.isQuietingDown()) {
            LOGGER.log(Level.FINE, "Not provisioning nodes, Jenkins instance is quieting down");
            return Collections.emptyList();
        } else if (jenkinsInstance.isTerminating()) {
            LOGGER.log(Level.FINE, "Not provisioning nodes, Jenkins instance is terminating");
            return Collections.emptyList();
        }

        /*
         * Templates matching a label are candidates for the same work. With rotation enabled they
         * are rotated so the label spreads across the interchangeable instance types the admin
         * configured; otherwise they keep their configured order. Everything below operates on the
         * resolved order, so the fallback to the next template behaves the same either way.
         */
        final List<SlaveTemplate> ordered = orderTemplatesForLabel(label, matchingTemplates);

        if (ordered.isEmpty()) {
            return Collections.emptyList();
        }

        final int executorsPerAgent = Math.max(1, ordered.get(0).getNumExecutors());
        // Round up: a workload that does not fill an agent still needs one.
        final int wanted = (excessWorkload + executorsPerAgent - 1) / executorsPerAgent;
        if (wanted <= 0) {
            return Collections.emptyList();
        }

        LOGGER.log(
                Level.INFO,
                "Attempting to provision {0} agent(s) for {1}, needed by an excess workload of {2} unit(s)",
                new Object[] {wanted, label, excessWorkload});

        /*
         * Recorded before the walk is handed off rather than inside it, so that a cloud which has
         * just been asked for agents does not look idle to orphan cleanup during the moment
         * between accepting the request and the thread picking it up.
         */
        final ProvisioningWalk walk = new ProvisioningWalk(System.currentTimeMillis());
        walksInProgress.add(walk);

        /*
         * One slot per agent asked for, handed to the provisioner as planned nodes so the request
         * is visible as pending work straight away rather than only once EC2 has answered. Each is
         * filled by the walk as it obtains an agent, and any the walk does not reach is closed
         * empty, so a request the group cannot meet gives its capacity back instead of standing as
         * demand that is already met.
         */
        final List<CompletableFuture<Node>> slots = new ArrayList<>(wanted);
        for (int i = 0; i < wanted; i++) {
            slots.add(new CompletableFuture<>());
        }
        final AtomicInteger nextSlot = new AtomicInteger();

        final long requestedAtMillis = System.currentTimeMillis();
        PROVISIONING_EXECUTOR.execute(() -> {
            try {
                provisionAndAttach(ordered, wanted, requestedAtMillis, slave -> {
                    int index = nextSlot.getAndIncrement();
                    if (index < slots.size()) {
                        slots.get(index).complete(slave);
                    }
                });
            } finally {
                walksInProgress.remove(walk);
                slots.forEach(slot -> slot.complete(null));
            }
        });

        /*
         * The backstop for a walk that neither finishes nor fails. Without it such a walk would
         * leave its slots open, and a planned node that never resolves tells the provisioner the
         * demand behind it is being met, which is how a single wedged launch used to hold up a
         * whole label for as long as it ran.
         */
        Timer.get()
                .schedule(
                        () -> slots.forEach(slot -> slot.complete(null)),
                        PLANNED_NODE_TIMEOUT_MS,
                        TimeUnit.MILLISECONDS);

        List<PlannedNode> planned = new ArrayList<>(wanted);
        String displayName = ordered.get(0).getDisplayName();
        for (CompletableFuture<Node> slot : slots) {
            planned.add(new PlannedNode(displayName, slot, executorsPerAgent));
        }
        return planned;
    }

    /**
     * Forgets walks older than the TTL.
     *
     * <p>A walk removes its own record, so one still listed past the TTL belongs to a thread that
     * died or is wedged in a retry. Dropping it is what keeps such a walk from making the cloud
     * look permanently busy to the idle check.
     */
    private void expireStaleWalks() {
        long cutoff = System.currentTimeMillis() - IN_FLIGHT_INSTANCE_TTL_MS;
        walksInProgress.removeIf(walk -> walk.startedAtMillis < cutoff);
    }

    /** A pass over a label's templates that has started asking EC2 for agents and not yet finished. */
    private static final class ProvisioningWalk {

        private final long startedAtMillis;

        ProvisioningWalk(long startedAtMillis) {
            this.startedAtMillis = startedAtMillis;
        }
    }

    /**
     * Walks the label group for {@code number} agents, attaching each one as EC2 grants it.
     *
     * <p>Attaching per template rather than once at the end matters when the request spans several
     * instance types: the agents the first template supplied can start builds while the templates
     * behind it are still being asked for the remainder.
     */
    private void provisionAndAttach(
            @NonNull List<SlaveTemplate> ordered,
            int number,
            long requestedAtMillis,
            @NonNull Consumer<EC2AbstractSlave> onAttached) {
        /*
         * Timed from when the request arrived rather than from here, so the figure covers the wait
         * for a provisioning thread as well as the calls to EC2. What it does not cover is the wait
         * for the request itself: Jenkins only runs a provisioning cycle every
         * hudson.model.LoadStatistics.clock milliseconds, ten seconds by default, and a queued
         * build waits through that before this cloud is asked for anything.
         */
        AtomicBoolean firstReported = new AtomicBoolean();
        try {
            List<EC2AbstractSlave> provisioned = provisionFromGroup(ordered, 0, number, (template, slaves) -> {
                if (firstReported.compareAndSet(false, true)) {
                    LOGGER.log(Level.INFO, "First of {0} agent(s) launched {1}ms after the request", new Object[] {
                        number, System.currentTimeMillis() - requestedAtMillis
                    });
                }
                attachAndConnect(template, slaves, onAttached);
            });
            int obtained = provisioned == null ? 0 : provisioned.size();
            LOGGER.log(Level.INFO, "Launched {0} of the {1} agent(s) asked for in {2}ms", new Object[] {
                obtained, number, System.currentTimeMillis() - requestedAtMillis
            });
            if (obtained < number) {
                LOGGER.log(
                        Level.INFO,
                        "The template group supplied {0} of the {1} agent(s) asked for; the rest will be re-requested on the next provisioning cycle",
                        new Object[] {obtained, number});
            }
        } catch (RuntimeException e) {
            LOGGER.log(Level.WARNING, "Exception provisioning from template group", e);
        }
    }

    /**
     * Adds agents to Jenkins straight away and brings them online in the background.
     *
     * <p>The node appears before the instance is RUNNING on purpose: it is real capacity that has
     * been paid for, the queue can be matched against it, and a node that never comes online is
     * visible rather than hidden inside a pending launch. An instance that dies on the way up takes
     * its node with it.
     */
    private void attachAndConnect(
            @NonNull SlaveTemplate t,
            @NonNull List<EC2AbstractSlave> slaves,
            @NonNull Consumer<EC2AbstractSlave> onAttached) {
        Jenkins jenkinsInstance = Jenkins.get();
        for (EC2AbstractSlave slave : slaves) {
            if (slave == null) {
                continue;
            }
            try {
                jenkinsInstance.addNode(slave);
                // The node now shows the instance is spoken for, so the launch's claim can go.
                releaseLaunched(slave.getInstanceId());
                /*
                 * Reported against a planned node only once it is a node. The provisioner adds
                 * whatever a slot resolves to, and adding a node it already holds is a no-op, so
                 * this hands back the same instance rather than a second copy of it.
                 */
                onAttached.accept(slave);
            } catch (IOException e) {
                LOGGER.log(Level.WARNING, "Failed to attach " + slave.getNodeName(), e);
                continue;
            }
            // The group is homogeneous, but the agent may have come from a later template than the
            // one planned, so log against its own template.
            waitForRunningAndConnectAsync(templateOf(slave, t), slave).thenAccept(node -> {
                if (node == null) {
                    removeFailedNode(jenkinsInstance, slave);
                }
            });
        }
        scheduleQueueMaintenance();
    }

    /** Claims instances a launch has just been given, until it has attached agents to them. */
    void recordLaunched(@NonNull Collection<Instance> instances) {
        long now = System.currentTimeMillis();
        for (Instance instance : instances) {
            String instanceId = instance.instanceId();
            if (instanceId != null && !instanceId.isBlank()) {
                unattachedLaunches.put(instanceId, now);
            }
        }
    }

    /**
     * Releases an instance once its agent is attached, from which point the agent itself is what
     * shows the instance is spoken for.
     */
    void releaseLaunched(@CheckForNull String instanceId) {
        if (instanceId != null) {
            unattachedLaunches.remove(instanceId);
        }
    }

    /**
     * @return whether a launch is still expected to attach an agent to this instance. A claim older
     *     than the grace belongs to a launch that died on the way, and holding it any longer would
     *     keep an instance nothing is coming back for out of reach for good.
     */
    boolean isClaimedByRecentLaunch(@CheckForNull String instanceId) {
        if (instanceId == null) {
            return false;
        }
        long cutoff = System.currentTimeMillis() - EC2OrphanedInstanceInventory.ATTACH_GRACE_MILLIS;
        unattachedLaunches.values().removeIf(claimedAt -> claimedAt < cutoff);
        return unattachedLaunches.containsKey(instanceId);
    }

    /** Drops an agent whose instance never reached RUNNING, so the queue stops counting on it. */
    private static void removeFailedNode(Jenkins jenkinsInstance, EC2AbstractSlave slave) {
        /*
         * Marked before the node goes, while the instance can still be identified. The instance
         * outlives the node, and having been tried and failed is the whole difference between
         * capacity worth taking back and an instance that would swallow request after request.
         */
        String instanceId = slave.getInstanceId();
        EC2Cloud cloud = slave.getCloud();
        if (cloud != null && instanceId != null && !instanceId.isEmpty()) {
            EC2AgentConnectedTagger.markUsed(cloud, instanceId, EC2Tag.TAG_NAME_JENKINS_AGENT_ATTEMPTED);
        }
        try {
            jenkinsInstance.removeNode(slave);
            LOGGER.log(Level.INFO, "Removed {0}, whose instance never came up", slave.getNodeName());
        } catch (IOException e) {
            LOGGER.log(Level.WARNING, "Failed to remove " + slave.getNodeName(), e);
        }
    }

    /**
     * @return the template an agent was actually provisioned from, or {@code fallback} when it can
     *     no longer be resolved.
     */
    private SlaveTemplate templateOf(EC2AbstractSlave slave, SlaveTemplate fallback) {
        SlaveTemplate actual = getTemplateByDescription(slave.templateDescription);
        return actual == null ? fallback : actual;
    }

    /**
     * Resolves the order in which the templates matching a label are tried.
     *
     * @return the rotation order when {@link #isRoundRobinTemplatesByLabel()} is enabled, and the
     *     configured order otherwise.
     */
    @Restricted(NoExternalUse.class)
    public List<SlaveTemplate> orderTemplatesForLabel(Label label, Collection<SlaveTemplate> matching) {
        if (!roundRobinTemplatesByLabel) {
            return new ArrayList<>(matching);
        }
        return getRotation().order(label == null ? "" : label.getName(), matching);
    }

    /**
     * Provisions {@code number} instances from the label group, starting at {@code startIndex} and
     * asking the next template for whatever the ones before it could not supply.
     *
     * <p>Failing over here rather than returning {@code null} is what makes a label provision as
     * fast as its fastest available instance type: an insufficient-capacity error used to cost a
     * whole {@link hudson.slaves.NodeProvisioner} cycle before another template was tried. Only a
     * capacity error puts a template into the rotation cooldown; being at its instance cap or
     * failing for any other reason just moves on to the next candidate for this request.
     *
     * <p>A template that delivers some of the request but not all of it is treated the same way as
     * one that delivered nothing: the remainder is offered to the templates behind it, and the
     * request is only short once the whole group has been asked. EC2 launches as many instances as
     * it can rather than refusing a request it can only partly fill, and an instance type is a
     * single spot pool, so a wide request routinely needs more than one of them.
     *
     * <p>Under {@link #isNoDelayProvisioning()} the group is walked again for whatever is still
     * missing, for as long as the walks keep delivering. Spot capacity is granted in pieces, and
     * one pass only offers each pool a single share of the request, so a burst that one pass leaves
     * short is otherwise short until the next provisioning cycle. That option already says this
     * cloud values getting the agents over what they cost, which is the trade being made here: the
     * extra passes are more calls to EC2, spent on the instance types and zones the earlier passes
     * did not get everything from.
     *
     * @param onProvisioned notified with each template's agents as soon as that template supplies
     *     them, so a caller can put them to work without waiting for the rest of the walk.
     * @return the provisioned agents, or {@code null} if no template in the group could provide any.
     */
    private List<EC2AbstractSlave> provisionFromGroup(
            List<SlaveTemplate> ordered,
            int startIndex,
            int number,
            BiConsumer<SlaveTemplate, List<EC2AbstractSlave>> onProvisioned) {
        final List<EC2AbstractSlave> provisioned = new ArrayList<>();
        final long deadline = System.currentTimeMillis() + NO_DELAY_FALLBACK_BUDGET_MS;
        int obtainedBeforePass;
        do {
            obtainedBeforePass = provisioned.size();
            provisionOnePass(ordered, startIndex, number, onProvisioned, provisioned);
        } while (shouldWalkGroupAgain(provisioned.size(), obtainedBeforePass, number, deadline));
        return provisioned.isEmpty() ? null : provisioned;
    }

    /**
     * Decides whether the group is worth another walk for the rest of a request.
     *
     * <p>A pass that added nothing is the signal to stop. Every template has just been asked and
     * none of them had anything, so asking the same group again in the same moment would only add
     * calls to an EC2 that is already saying no, and risk the throttling that would slow down the
     * launches that do succeed. The request keeps whatever it obtained and the provisioner asks
     * again on its next cycle.
     *
     * @param obtained how many agents the walks have delivered so far.
     * @param obtainedBeforePass how many had been delivered before the pass that just finished.
     * @param deadline when to stop regardless, so a group that keeps yielding one agent at a time
     *     cannot hold a request open indefinitely.
     */
    private boolean shouldWalkGroupAgain(int obtained, int obtainedBeforePass, int number, long deadline) {
        if (obtained >= number || !isNoDelayProvisioning()) {
            return false;
        }
        if (obtained == obtainedBeforePass) {
            return false;
        }
        if (System.currentTimeMillis() >= deadline) {
            LOGGER.log(
                    Level.INFO,
                    "Stopping after {0} of the {1} agent(s) asked for: the group is still delivering but has run out of time for this request",
                    new Object[] {obtained, number});
            return false;
        }
        LOGGER.log(
                Level.INFO,
                "Walking the group again for the remaining {0} agent(s) of {1}, as no-delay provisioning is enabled",
                new Object[] {number - obtained, number});
        return true;
    }

    /**
     * Asks each template in turn for what the request is still missing, adding what they supply to
     * {@code provisioned}.
     */
    private void provisionOnePass(
            List<SlaveTemplate> ordered,
            int startIndex,
            int number,
            BiConsumer<SlaveTemplate, List<EC2AbstractSlave>> onProvisioned,
            List<EC2AbstractSlave> provisioned) {
        for (int i = startIndex; i < ordered.size(); i++) {
            final SlaveTemplate t = ordered.get(i);
            final int remaining = number - provisioned.size();
            try {
                List<EC2AbstractSlave> slaves = provisionFromTemplate(t, remaining);
                if (slaves != null && !slaves.isEmpty()) {
                    provisioned.addAll(slaves);
                    onProvisioned.accept(t, slaves);
                    if (provisioned.size() >= number) {
                        return;
                    }
                    LOGGER.log(
                            Level.INFO,
                            "{0}. Provisioned {1} of the {2} instance(s) asked for, offering the rest to the next template",
                            new Object[] {t, slaves.size(), remaining});
                } else {
                    LOGGER.log(Level.INFO, "{0}. Provisioning returned no instances, trying next template", t);
                }
            } catch (AwsServiceException e) {
                String errorCode =
                        e.awsErrorDetails() == null ? null : e.awsErrorDetails().errorCode();
                if (SlaveTemplate.isInsufficientCapacityError(errorCode)) {
                    getRotation().markTemplateUnavailable(t, ordered.size());
                    LOGGER.log(
                            Level.INFO,
                            String.format(
                                    "Template %s has insufficient capacity for instance type %s (%s); trying next template",
                                    t.getDescription(), t.getType(), errorCode));
                } else {
                    LOGGER.log(Level.WARNING, t + ". Exception during provisioning, trying next template", e);
                    if ("RequestExpired".equals(errorCode) || "ExpiredToken".equals(errorCode)) {
                        LOGGER.log(Level.INFO, "Reconnecting to EC2 due to RequestExpired or ExpiredToken error");
                        try {
                            reconnectToEc2();
                        } catch (IOException e2) {
                            LOGGER.log(Level.WARNING, "Failed to reconnect ec2", e2);
                        }
                    }
                }
            } catch (SdkException | IOException e) {
                LOGGER.log(Level.WARNING, t + ". Exception during provisioning, trying next template", e);
            }
        }
    }

    /**
     * Provisions up to {@code number} agents from an ordered group of templates and attaches them
     * to Jenkins, taking what each template can deliver and asking the next one for the rest.
     *
     * <p>For callers that are not the {@link hudson.slaves.NodeProvisioner}, which attaches the
     * nodes it planned itself. Warming hot spares goes through here so a label reaches its target
     * within one pass, across as many instance types as it takes, rather than being limited to
     * whatever the template at the head of its group happens to have.
     *
     * @return the number of agents provisioned and attached, which is less than {@code number} when
     *     the group as a whole could not supply it.
     */
    @Restricted(NoExternalUse.class)
    public int provisionAcrossGroup(@NonNull List<SlaveTemplate> ordered, int number) {
        Jenkins jenkinsInstance = Jenkins.get();
        if (jenkinsInstance.isQuietingDown()) {
            LOGGER.log(Level.FINE, "Not provisioning nodes, Jenkins instance is quieting down");
            return 0;
        } else if (jenkinsInstance.isTerminating()) {
            LOGGER.log(Level.FINE, "Not provisioning nodes, Jenkins instance is terminating");
            return 0;
        }

        /*
         * Attached as each template supplies them, not once the walk is over. Until an instance has
         * a node, nothing on the Jenkins side points at it, so the templates still to be asked see
         * the ones already launched as orphans and adopt them to meet their own share of the
         * request. The walk then reports instances it never launched and stops short of the number
         * asked for.
         */
        AtomicInteger attached = new AtomicInteger();
        provisionFromGroup(ordered, 0, number, (template, slaves) -> {
            for (EC2AbstractSlave slave : slaves) {
                if (slave == null) {
                    continue;
                }
                try {
                    attachSlavesToJenkins(
                            jenkinsInstance, Collections.singletonList(slave), templateOf(slave, template));
                    attached.incrementAndGet();
                } catch (IOException e) {
                    LOGGER.log(Level.WARNING, "Failed to attach " + slave.getNodeName(), e);
                }
            }
        });
        return attached.get();
    }

    /**
     * Provisions up to {@code number} instances from a single template, respecting its instance cap.
     *
     * <p>The capacity is claimed under the counting lock and the launch then runs without it, so a
     * request that arrives moments later counts the claim against the cap even though neither the
     * cached count nor EC2 itself reports the instances yet. Two concurrent requests would
     * otherwise both pass the same cap.
     *
     * @return the provisioned agents, or {@code null} if the template is at its cap.
     * @see <a href="https://github.com/jenkinsci/ec2-plugin/issues/2030">ec2-plugin issue 2030</a>
     */
    private List<EC2AbstractSlave> provisionFromTemplate(SlaveTemplate t, int number) throws IOException {
        CapacityReservation reservation = reserveCapacity(t, number);
        if (reservation == null) {
            LOGGER.log(Level.INFO, "{0}. Cannot provision - no capacity", t);
            return null;
        }
        try {
            if (reservation.count != number) {
                LOGGER.log(
                        Level.INFO,
                        String.format(
                                "%d nodes were requested for the template %s, "
                                        + "but because of instance cap only %d can be provisioned",
                                number, t, reservation.count));
            }

            List<EC2AbstractSlave> slaves =
                    t.provision(reservation.count, EnumSet.of(SlaveTemplate.ProvisionOptions.ALLOW_CREATE));
            recordInFlight(t, slaves);
            return slaves;
        } finally {
            releaseCapacity(reservation);
        }
    }

    /**
     * Waits for the instance to reach RUNNING, adds the node to Jenkins, connects, then returns it.
     * Runs on Computer.threadPoolForRemoting to avoid blocking the provisioning executor.
     */
    private CompletableFuture<Node> waitForRunningAndConnectAsync(final SlaveTemplate t, final EC2AbstractSlave slave) {
        return CompletableFuture.supplyAsync(
                () -> {
                    int retryCount = 0;
                    final int describeLimit = 2;
                    final long deadline = System.currentTimeMillis() + LAUNCH_DEADLINE_MS;
                    while (true) {
                        /*
                         * An instance that stays PENDING is not an error any of the checks below
                         * recognise, so without a deadline this waits on it for as long as Jenkins
                         * runs, and its node sits in Jenkins the whole time being counted as
                         * capacity on the way that never arrives.
                         */
                        if (System.currentTimeMillis() >= deadline) {
                            LOGGER.log(
                                    Level.WARNING,
                                    "{0} Gave up waiting for {1} to come up after {2} minute(s)",
                                    new Object[] {
                                        t, slave.getNodeName(), TimeUnit.MILLISECONDS.toMinutes(LAUNCH_DEADLINE_MS)
                                    });
                            return null;
                        }
                        String instanceId = slave.getInstanceId();
                        if (slave instanceof EC2SpotSlave) {
                            if (((EC2SpotSlave) slave).isSpotRequestDead()) {
                                LOGGER.log(
                                        Level.WARNING,
                                        "{0} Spot request died, can't do anything. Terminate provisioning",
                                        t);
                                return null;
                            }
                            if (instanceId == null || instanceId.isEmpty()) {
                                try {
                                    Thread.sleep(5000);
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                    return null;
                                }
                                continue;
                            }
                        }

                        try {
                            Instance instance = CloudHelper.getInstanceWithRetry(instanceId, slave.getCloud());
                            if (instance == null) {
                                LOGGER.log(
                                        Level.WARNING,
                                        "{0} Can't find instance with instance id `{1}` in cloud {2}. Terminate provisioning ",
                                        new Object[] {t, instanceId, slave.cloudName});
                                return null;
                            }

                            // Free while we hold a description: whether this is a spot instance
                            // decides whether it is worth watching for a reclamation notice.
                            slave.noteLifecycle(instance);

                            InstanceStateName state = instance.state().name();
                            if (state.equals(InstanceStateName.RUNNING)) {
                                long secondsSinceStart = Instant.now().until(instance.launchTime(), ChronoUnit.SECONDS);
                                LOGGER.log(
                                        Level.INFO,
                                        "{0} Node {1} moved to RUNNING state in {2} seconds and is ready to be connected by Jenkins",
                                        new Object[] {t, slave.getNodeName(), secondsSinceStart});
                                Computer c = slave.toComputer();
                                if (c == null) {
                                    return null;
                                }
                                c.connect(false);
                                /*
                                 * Running is not the same as usable. Reporting success at the point
                                 * the instance boots leaves a node that failed to connect attached
                                 * and counted as capacity on the way, which holds demand down for
                                 * as long as it sits there and is how a label ends up with a crowd
                                 * of agents that are forever launching. Failing instead lets the
                                 * caller take the node away and put the instance back within reach
                                 * of cleanup.
                                 */
                                if (!awaitOnline(c, deadline)) {
                                    LOGGER.log(
                                            Level.WARNING,
                                            "{0} Node {1} reached RUNNING but never came online; giving up on it",
                                            new Object[] {t, slave.getNodeName()});
                                    return null;
                                }
                                scheduleQueueMaintenance();
                                return slave;
                            }

                            if (!state.equals(InstanceStateName.PENDING)) {
                                if (retryCount >= describeLimit) {
                                    LOGGER.log(
                                            Level.WARNING,
                                            "Instance {0} did not move to running after {1} attempts, terminating provisioning",
                                            new Object[] {instanceId, retryCount});
                                    return null;
                                }
                                LOGGER.log(
                                        Level.INFO,
                                        "Attempt {0}: {1}. Node {2} is neither pending, neither running, it''s {3}. Will try again after 5s",
                                        new Object[] {retryCount, t, slave.getNodeName(), state});
                                retryCount++;
                            }

                            Thread.sleep(5000);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            return null;
                        } catch (SdkException e) {
                            LOGGER.log(Level.WARNING, t + ". Exception waiting for instance", e);
                            return null;
                        }
                    }
                },
                Computer.threadPoolForRemoting);
    }

    /**
     * @return whether the computer came online before the deadline passed.
     */
    private static boolean awaitOnline(Computer c, long deadlineMillis) throws InterruptedException {
        while (!c.isOnline()) {
            if (System.currentTimeMillis() >= deadlineMillis) {
                return false;
            }
            Thread.sleep(ONLINE_POLL_INTERVAL_MS);
        }
        return true;
    }

    private static void attachSlavesToJenkins(Jenkins jenkins, List<EC2AbstractSlave> slaves, SlaveTemplate t)
            throws IOException {
        for (final EC2AbstractSlave slave : slaves) {
            if (slave == null) {
                LOGGER.warning("Can't raise node for " + t);
                continue;
            }

            Computer c = slave.toComputer();
            if (slave.getStopOnTerminate() && c != null) {
                PROVISIONING_EXECUTOR.execute(() -> {
                    try {
                        c.connect(false);
                    } catch (Exception e) {
                        LOGGER.log(Level.FINE, "Error connecting " + c.getName(), e);
                    }
                });
            }
            jenkins.addNode(slave);
            // The node now shows the instance is spoken for, so the launch's claim can go.
            if (t.getParent() != null) {
                t.getParent().releaseLaunched(slave.getInstanceId());
            }
        }
    }

    public void provision(SlaveTemplate t, int number) {

        Jenkins jenkinsInstance = Jenkins.get();
        if (jenkinsInstance.isQuietingDown()) {
            LOGGER.log(Level.FINE, "Not provisioning nodes, Jenkins instance is quieting down");
            return;
        } else if (jenkinsInstance.isTerminating()) {
            LOGGER.log(Level.FINE, "Not provisioning nodes, Jenkins instance is terminating");
            return;
        }

        try {
            LOGGER.log(Level.INFO, "{0}. Attempting to provision {1} agent(s)", new Object[] {t, number});
            final List<EC2AbstractSlave> slaves = getNewOrExistingAvailableSlave(t, number, false);

            if (slaves == null || slaves.isEmpty()) {
                LOGGER.warning("Can't raise nodes for " + t);
                return;
            }

            attachSlavesToJenkins(jenkinsInstance, slaves, t);
            invalidateInstanceCountCache();

            LOGGER.log(Level.INFO, "{0}. Attempting provision finished", t);
            LOGGER.log(Level.INFO, "We have now {0} computers, waiting for {1} more", new Object[] {
                Jenkins.get().getComputers().length, number
            });
        } catch (SdkException | IOException e) {
            LOGGER.log(Level.WARNING, t + ". Exception during provisioning", e);
        }
    }

    /**
     * Helper method to reattach lost EC2 node agents @Issue("JENKINS-57795")
     *
     * @param jenkinsInstance Jenkins object that the nodes are to be re-attached to.
     * @param template The corresponding SlaveTemplate of the nodes that are to be re-attached
     * @param requestedNum The requested number of nodes to re-attach. We don't go above this in the case its value corresponds to an instance cap.
     */
    void attemptReattachOrphanOrStoppedNodes(Jenkins jenkinsInstance, SlaveTemplate template, int requestedNum)
            throws IOException {
        LOGGER.info("Attempting to wake & re-attach orphan/stopped nodes");
        Ec2Client ec2 = this.connect();
        DescribeInstancesResponse diResult = template.getDescribeInstanceResult(ec2, true);
        List<Instance> orphansOrStopped = template.findOrphansOrStopped(diResult, requestedNum);
        template.wakeOrphansOrStoppedUp(ec2, orphansOrStopped);
        /* If the number of possible nodes to re-attach is greater than the number of nodes requested, will only attempt to re-attach up to the number requested */
        while (orphansOrStopped.size() > requestedNum) {
            orphansOrStopped.remove(0);
        }
        attachSlavesToJenkins(jenkinsInstance, template.toSlaves(orphansOrStopped), template);
        if (!orphansOrStopped.isEmpty()) {
            invalidateInstanceCountCache();
            LOGGER.info("Found and re-attached " + orphansOrStopped.size() + " orphan/stopped nodes");
        }
    }

    @Override
    public boolean canProvision(Label label) {
        return !getTemplates(label).isEmpty();
    }

    protected AwsCredentialsProvider createCredentialsProvider() {
        return createCredentialsProvider(
                isUseInstanceProfileForCredentials(),
                getCredentialsId(),
                getRoleArn(),
                getRoleSessionName(),
                getRegion());
    }

    public static String getSlaveTypeTagValue(String slaveType, String templateDescription) {
        return templateDescription != null ? slaveType + "_" + templateDescription : slaveType;
    }

    public static AwsCredentialsProvider createCredentialsProvider(
            final boolean useInstanceProfileForCredentials, final String credentialsId) {
        if (useInstanceProfileForCredentials) {
            return InstanceProfileCredentialsProvider.create();
        } else if (credentialsId == null || credentialsId.isBlank()) {
            return DefaultCredentialsProvider.builder().build();
        } else {
            AmazonWebServicesCredentials credentials = getCredentials(credentialsId);
            if (credentials != null) {
                return StaticCredentialsProvider.create(credentials.resolveCredentials());
            }
        }
        return DefaultCredentialsProvider.builder().build();
    }

    public static AwsCredentialsProvider createCredentialsProvider(
            final boolean useInstanceProfileForCredentials,
            final String credentialsId,
            final String roleArn,
            final String roleSessionName,
            final String region) {

        AwsCredentialsProvider provider = createCredentialsProvider(useInstanceProfileForCredentials, credentialsId);

        if (roleArn != null && !roleArn.isEmpty()) {
            AssumeRoleRequest assumeRoleRequest = AssumeRoleRequest.builder()
                    .roleArn(roleArn)
                    .roleSessionName(
                            roleSessionName != null && !roleSessionName.isBlank() ? roleSessionName : "Jenkins")
                    .build();

            StsClientBuilder stsClientBuilder = StsClient.builder()
                    .credentialsProvider(provider)
                    .httpClient(getHttpClient())
                    .overrideConfiguration(createClientOverrideConfiguration());
            Region parsed = parseRegion(region);
            if (parsed != null) {
                stsClientBuilder.region(parsed);
            }
            StsClient stsClient = stsClientBuilder.build();

            return StsAssumeRoleCredentialsProvider.builder()
                    .stsClient(stsClient)
                    .refreshRequest(assumeRoleRequest)
                    .build();
        }

        return provider;
    }

    @CheckForNull
    private static AmazonWebServicesCredentials getCredentials(@CheckForNull String credentialsId) {
        if (credentialsId == null || credentialsId.isBlank()) {
            return null;
        }
        return CredentialsMatchers.firstOrNull(
                CredentialsProvider.lookupCredentialsInItemGroup(
                        AmazonWebServicesCredentials.class, Jenkins.get(), ACL.SYSTEM2, Collections.emptyList()),
                CredentialsMatchers.withId(credentialsId));
    }

    private Ec2Client reconnectToEc2() throws IOException {
        synchronized (this) {
            connection = AmazonEC2Factory.getInstance()
                    .connect(createCredentialsProvider(), parseRegion(getRegion()), parseEndpoint(getAltEC2Endpoint()));
            return connection;
        }
    }

    /**
     * Connects to EC2 and returns {@link Ec2Client}, which can then be used to communicate with EC2.
     */
    public Ec2Client connect() throws SdkException {
        try {
            if (connection != null) {
                return connection;
            } else {
                return reconnectToEc2();
            }
        } catch (IOException e) {
            throw SdkException.create("Failed to retrieve the endpoint", e);
        }
    }

    public static SdkHttpClient getHttpClient() {
        Jenkins instance = Jenkins.getInstanceOrNull();

        ProxyConfiguration proxy = instance != null ? instance.proxy : null;
        ApacheHttpClient.Builder builder = ApacheHttpClient.builder();
        if (proxy != null && proxy.name != null && !proxy.name.isEmpty()) {
            software.amazon.awssdk.http.apache.ProxyConfiguration.Builder proxyConfiguration =
                    software.amazon.awssdk.http.apache.ProxyConfiguration.builder()
                            .endpoint(URI.create(String.format("http://%s:%s", proxy.name, proxy.port)));
            if (proxy.getUserName() != null) {
                proxyConfiguration.username(proxy.getUserName());
                proxyConfiguration.password(Secret.toString(proxy.getSecretPassword()));
            }
            List<Pattern> patterns = proxy.getNoProxyHostPatterns();
            if (patterns != null && !patterns.isEmpty()) {
                patterns.stream().map(Pattern::pattern).forEach(proxyConfiguration::addNonProxyHost);
            }
            builder.proxyConfiguration(proxyConfiguration.build());
        }
        return builder.build();
    }

    public static ClientOverrideConfiguration createClientOverrideConfiguration() {
        // Default retry limit (3) is low and often cause problems. Raise it a bit.
        // See: https://issues.jenkins-ci.org/browse/JENKINS-26800
        //
        // No timeout is set here on purpose. It would apply to RunInstances and
        // RequestSpotInstances as well, and those are not safe to abandon or repeat: the plugin
        // sends no client token, so a retried launch is a second launch, and a launch abandoned
        // after EC2 accepted it leaves an instance running that no agent will ever claim. The
        // read-only counting calls are the ones that need a ceiling, and they set one per request.
        // See COUNT_API_CALL_TIMEOUT.
        ClientOverrideConfiguration config = ClientOverrideConfiguration.builder()
                .putAdvancedOption(SdkAdvancedClientOption.SIGNER, Aws4Signer.create())
                .retryPolicy(RetryPolicy.builder()
                        .numRetries(16)
                        .retryCondition(AndRetryCondition.create(
                                RetryCondition.defaultRetryCondition(), EC2Cloud::isWorthRetrying))
                        .build())
                .build();
        return config;
    }

    /**
     * @return whether a failed call is worth sending again, which for a zone that has run out of
     *     capacity it is not.
     *     <p>EC2 reports insufficient capacity as a 500, so the SDK counts it as the server having
     *     a bad moment and sends the request again, sixteen times, backing off up to twenty seconds
     *     between attempts. A launch into an exhausted zone therefore sat in the SDK for around two
     *     minutes before the plugin was told what EC2 had said in the first second, and the request
     *     could not move to the zone next door until it was. It is not a transient failure: the
     *     answer is about that instance type in that zone right now, repeating the question does
     *     not change it, and nothing was launched, so there is nothing to strand by giving up.
     */
    private static boolean isWorthRetrying(RetryPolicyContext context) {
        Throwable exception = context.exception();
        if (exception instanceof AwsServiceException awsFailure && awsFailure.awsErrorDetails() != null) {
            return !SlaveTemplate.isInsufficientCapacityError(
                    awsFailure.awsErrorDetails().errorCode());
        }
        return true;
    }

    /* Parse a url or return a sensible error */
    public static URL checkEndPoint(String url) throws FormValidation {
        try {
            return new URL(url);
        } catch (MalformedURLException ex) {
            throw FormValidation.error("Endpoint URL is not a valid URL");
        }
    }

    @CheckForNull
    private static SSHUserPrivateKey getSshCredential(String id, ItemGroup context) {

        SSHUserPrivateKey credential = CredentialsMatchers.firstOrNull(
                CredentialsProvider.lookupCredentialsInItemGroup(
                        SSHUserPrivateKey.class, // (1)
                        context,
                        null,
                        Collections.emptyList()),
                CredentialsMatchers.withId(id));

        if (credential == null) {
            LOGGER.log(
                    Level.WARNING,
                    "EC2 Plugin could not find the specified credentials ({0}) in the Jenkins Global Credentials Store, EC2 Plugin for cloud must be manually reconfigured",
                    new String[] {id});
        }

        return credential;
    }

    @Extension
    @Symbol("amazonEC2")
    public static class DescriptorImpl extends Descriptor<Cloud> {

        @Override
        public String getDisplayName() {
            return "Amazon EC2";
        }

        public InstanceType[] getInstanceTypes() {
            return InstanceType.values();
        }

        @POST
        public FormValidation doCheckUseInstanceProfileForCredentials(@QueryParameter boolean value) {
            if (!Jenkins.get().hasPermission(Jenkins.ADMINISTER) || !value) {
                return FormValidation.ok();
            }
            try {
                InstanceProfileCredentialsProvider.builder().build().resolveCredentials();
                return FormValidation.ok();
            } catch (SdkException e) {
                return FormValidation.error(Messages.EC2Cloud_FailedToObtainCredentialsFromEC2(), e.getMessage());
            }
        }

        @POST
        public ListBoxModel doFillSshKeysCredentialsIdItems(
                @AncestorInPath ItemGroup context, @QueryParameter String sshKeysCredentialsId) {
            AbstractIdCredentialsListBoxModel result = new StandardListBoxModel();
            if (Jenkins.get().hasPermission(Jenkins.ADMINISTER)) {
                result = result.includeEmptyValue()
                        .includeMatchingAs(
                                Jenkins.getAuthentication2(),
                                context,
                                SSHUserPrivateKey.class,
                                Collections.emptyList(),
                                CredentialsMatchers.always())
                        .includeMatchingAs(
                                ACL.SYSTEM2,
                                context,
                                SSHUserPrivateKey.class,
                                Collections.emptyList(),
                                CredentialsMatchers.always())
                        .includeCurrentValue(sshKeysCredentialsId);
            }
            return result;
        }

        @NonNull
        @RequirePOST
        @Restricted(NoExternalUse.class)
        @VisibleForTesting
        public FormValidation doCheckRoleSessionName(
                @QueryParameter String roleArn, @QueryParameter String roleSessionName) {
            // Don't do anything if the user is only reading the configuration
            if (Jenkins.get().hasPermission(Jenkins.ADMINISTER)) {
                if (roleArn != null && !roleArn.isEmpty() && (roleSessionName == null || roleSessionName.isBlank())) {
                    return FormValidation.warning(
                            "Session Name is recommended when specifying an Arn Role. If empty, 'Jenkins' will be used.");
                }
            }
            return FormValidation.ok();
        }

        @RequirePOST
        public FormValidation doCheckSshKeysCredentialsId(
                @AncestorInPath ItemGroup context, @QueryParameter String value) throws IOException, ServletException {
            if (!Jenkins.get().hasPermission(Jenkins.ADMINISTER)) {
                // Don't do anything if the user is only reading the configuration
                return FormValidation.ok();
            }

            String privateKey;
            List<FormValidation> validations = new ArrayList<>();

            if (System.getProperty(SSH_PRIVATE_KEY_FILEPATH, "").isEmpty()) {
                // not using a static ssh key file
                if (value == null || value.isEmpty()) {
                    return FormValidation.error("No ssh credentials selected and no private key file defined");
                }

                SSHUserPrivateKey sshCredential = getSshCredential(value, context);
                if (sshCredential != null) {
                    privateKey = sshCredential.getPrivateKey();
                } else {
                    return FormValidation.error("Failed to find credential \"" + value + "\" in store.");
                }
            } else {
                EC2PrivateKey k = EC2PrivateKey.fetchFromDisk();
                if (k == null) {
                    validations.add(FormValidation.error(
                            "Failed to find private key file " + System.getProperty(SSH_PRIVATE_KEY_FILEPATH)));
                    if (value != null && !value.isEmpty()) {
                        validations.add(FormValidation.warning(
                                "Private key file path defined, selected credential will be ignored"));
                    }
                    return FormValidation.aggregate(validations);
                }
                privateKey = k.getPrivateKey();
            }

            boolean hasStart = false, hasEnd = false;
            BufferedReader br = new BufferedReader(new StringReader(privateKey));
            String line;
            while ((line = br.readLine()) != null) {
                if (line.equals("-----BEGIN RSA PRIVATE KEY-----")
                        || line.equals("-----BEGIN OPENSSH PRIVATE KEY-----")) {
                    hasStart = true;
                }
                if (line.equals("-----END RSA PRIVATE KEY-----") || line.equals("-----END OPENSSH PRIVATE KEY-----")) {
                    hasEnd = true;
                }
            }
            if (!hasStart) {
                validations.add(FormValidation.error("This doesn't look like a private key at all"));
            }
            if (!hasEnd) {
                validations.add(FormValidation.error(
                        "The private key is missing the trailing 'END RSA PRIVATE KEY' marker. Copy&paste error?"));
            }

            if (!System.getProperty(SSH_PRIVATE_KEY_FILEPATH, "").isEmpty()) {
                if (value != null && !value.isEmpty()) {
                    validations.add(FormValidation.warning("Using private key file instead of selected credential"));
                } else {
                    validations.add(FormValidation.ok("Using private key file"));
                }
            }

            try {
                FIPS140Utils.ensurePrivateKeyInFipsMode(privateKey);
            } catch (IllegalArgumentException ex) {
                validations.add(FormValidation.error(ex, ex.getLocalizedMessage()));
            }

            validations.add(FormValidation.ok("SSH key validation successful"));
            return FormValidation.aggregate(validations);
        }

        /**
         * Tests the connection settings.
         * <p>
         * Overriding needs to {@code @RequirePOST}
         * @param region
         * @param useInstanceProfileForCredentials
         * @param credentialsId
         * @param sshKeysCredentialsId
         * @param roleArn
         * @param roleSessionName
         * @return the validation result
         * @throws IOException
         * @throws ServletException
         */
        @RequirePOST
        public FormValidation doTestConnection(
                @AncestorInPath ItemGroup context,
                @QueryParameter String region,
                @QueryParameter String altEC2Endpoint,
                @QueryParameter boolean useInstanceProfileForCredentials,
                @QueryParameter String credentialsId,
                @QueryParameter String sshKeysCredentialsId,
                @QueryParameter String roleArn,
                @QueryParameter String roleSessionName)
                throws IOException, ServletException {
            if (!Jenkins.get().hasPermission(Jenkins.ADMINISTER)) {
                return FormValidation.ok();
            }
            try {
                List<FormValidation> validations = new ArrayList<>();

                LOGGER.fine(() -> "begin doTestConnection()");
                String privateKey = "";
                if (System.getProperty(SSH_PRIVATE_KEY_FILEPATH, "").isEmpty()) {
                    LOGGER.fine(() -> "static credential is in use");
                    SSHUserPrivateKey sshCredential = getSshCredential(sshKeysCredentialsId, context);
                    if (sshCredential != null) {
                        privateKey = sshCredential.getPrivateKey();
                    } else {
                        return FormValidation.error(
                                "Failed to find credential \"" + sshKeysCredentialsId + "\" in store.");
                    }
                } else {
                    EC2PrivateKey k = EC2PrivateKey.fetchFromDisk();
                    if (k == null) {
                        validations.add(FormValidation.error(
                                "Failed to find private key file " + System.getProperty(SSH_PRIVATE_KEY_FILEPATH)));
                        if (sshKeysCredentialsId != null && !sshKeysCredentialsId.isEmpty()) {
                            validations.add(FormValidation.warning(
                                    "Private key file path defined, selected credential will be ignored"));
                        }
                        return FormValidation.aggregate(validations);
                    }
                    privateKey = k.getPrivateKey();
                }
                LOGGER.fine(() -> "private key found ok");

                if (Util.fixEmpty(region) == null) {
                    region = DEFAULT_EC2_HOST;
                }

                AwsCredentialsProvider credentialsProvider = createCredentialsProvider(
                        useInstanceProfileForCredentials, credentialsId, roleArn, roleSessionName, region);
                Ec2Client ec2 = AmazonEC2Factory.getInstance()
                        .connect(credentialsProvider, parseRegion(region), parseEndpoint(altEC2Endpoint));
                ec2.describeInstances();

                if (!privateKey.trim().isEmpty()) {
                    // check if this key exists
                    EC2PrivateKey pk = new EC2PrivateKey(privateKey);
                    if (pk.find(ec2) == null) {
                        validations.add(FormValidation.error(
                                "The EC2 key pair private key isn't registered to this EC2 region (fingerprint is "
                                        + pk.getFingerprint() + ")"));
                    }
                }

                if (!System.getProperty(SSH_PRIVATE_KEY_FILEPATH, "").isEmpty()) {
                    if (sshKeysCredentialsId != null && !sshKeysCredentialsId.isEmpty()) {
                        validations.add(
                                FormValidation.warning("Using private key file instead of selected credential"));
                    } else {
                        validations.add(FormValidation.ok("Using private key file"));
                    }
                }

                try {
                    FIPS140Utils.ensurePrivateKeyInFipsMode(privateKey);
                } catch (IllegalArgumentException ex) {
                    validations.add(FormValidation.error(ex, ex.getLocalizedMessage()));
                }

                validations.add(FormValidation.ok(Messages.EC2Cloud_Success()));
                return FormValidation.aggregate(validations);
            } catch (SdkException e) {
                LOGGER.log(Level.WARNING, "Failed to check EC2 credential", e);
                return FormValidation.error(e.getMessage());
            }
        }

        @RequirePOST
        public ListBoxModel doFillCredentialsIdItems(@AncestorInPath ItemGroup context) {
            if (!Jenkins.get().hasPermission(Jenkins.ADMINISTER)) {
                return new StandardListBoxModel();
            }
            return new StandardListBoxModel()
                    .includeEmptyValue()
                    .includeMatchingAs(
                            ACL.SYSTEM2,
                            context,
                            AmazonWebServicesCredentials.class,
                            Collections.emptyList(),
                            CredentialsMatchers.always());
        }

        @POST
        public FormValidation doCheckCloudName(@QueryParameter String value) {
            if (!Jenkins.get().hasPermission(Jenkins.ADMINISTER)) {
                return FormValidation.ok();
            }
            try {
                Jenkins.checkGoodName(value);
            } catch (Failure e) {
                return FormValidation.error(e.getMessage());
            }
            return FormValidation.ok();
        }

        @POST
        public FormValidation doCheckAltEC2Endpoint(@QueryParameter String value) {
            if (Util.fixEmpty(value) != null) {
                try {
                    new URL(value);
                } catch (MalformedURLException ignored) {
                    return FormValidation.error(Messages.EC2Cloud_MalformedUrl());
                }
            }
            return FormValidation.ok();
        }

        @RequirePOST
        public ListBoxModel doFillRegionItems(
                @QueryParameter String altEC2Endpoint,
                @QueryParameter boolean useInstanceProfileForCredentials,
                @QueryParameter String credentialsId)
                throws IOException, ServletException {
            ListBoxModel model = new ListBoxModel();
            if (Jenkins.get().hasPermission(Jenkins.ADMINISTER)) {
                try {
                    AwsCredentialsProvider credentialsProvider =
                            createCredentialsProvider(useInstanceProfileForCredentials, credentialsId);
                    URI endpoint = parseEndpoint(altEC2Endpoint);
                    Ec2Client client = AmazonEC2Factory.getInstance()
                            .connect(credentialsProvider, getBootstrapRegion(endpoint), endpoint);
                    DescribeRegionsResponse regions = client.describeRegions();
                    List<software.amazon.awssdk.services.ec2.model.Region> regionList = regions.regions();
                    for (software.amazon.awssdk.services.ec2.model.Region r : regionList) {
                        String name = r.regionName();
                        Region rr = Region.of(name);
                        RegionMetadata regionMetadata = rr != null ? RegionMetadata.of(rr) : null;
                        model.add(regionMetadata != null ? regionMetadata.description() : name, name);
                    }
                } catch (SdkClientException ex) {
                    // Ignore, as this may happen before the credentials are specified
                }
            }
            return model;
        }
    }

    public static void log(Logger logger, Level level, TaskListener listener, String message) {
        log(logger, level, listener, message, null);
    }

    public static void log(Logger logger, Level level, TaskListener listener, String message, Throwable exception) {
        logger.log(level, message, exception);
        if (listener != null) {
            if (exception != null) {
                message += " Exception: " + exception;
            }
            LogRecord lr = new LogRecord(level, message);
            lr.setLoggerName(LOGGER.getName());
            PrintStream printStream = listener.getLogger();
            printStream.print(sf.format(lr));
        }
    }

    @Extension
    public static class EC2ConnectionUpdater extends PeriodicWork {
        @Override
        public long getRecurrencePeriod() {
            return TimeUnit.SECONDS.toMillis(60);
        }

        @Override
        protected void doRun() throws IOException {
            Jenkins instance = Jenkins.get();
            if (instance.clouds != null) {
                for (Cloud cloud : instance.clouds) {
                    if (cloud instanceof EC2Cloud ec2_cloud) {
                        LOGGER.finer(() -> "Checking EC2 Connection on: " + ec2_cloud.getDisplayName());
                        try {
                            if (ec2_cloud.connection != null) {
                                List<Filter> filters = new ArrayList<>();
                                filters.add(Filter.builder()
                                        .name("tag-key")
                                        .values("bogus-EC2ConnectionKeepalive")
                                        .build());
                                DescribeInstancesRequest dir = DescribeInstancesRequest.builder()
                                        .filters(filters)
                                        .build();
                                ec2_cloud.connection.describeInstances(dir);
                            }
                        } catch (SdkException e) {
                            LOGGER.finer(() -> "Reconnecting to EC2 on: " + ec2_cloud.getDisplayName());
                            ec2_cloud.reconnectToEc2();
                        }
                    }
                }
            }
        }
    }
}
