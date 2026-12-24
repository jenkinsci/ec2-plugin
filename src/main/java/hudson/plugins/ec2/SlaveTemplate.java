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

import edu.umd.cs.findbugs.annotations.CheckForNull;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.Extension;
import hudson.Util;
import hudson.XmlFile;
import hudson.model.Describable;
import hudson.model.Descriptor;
import hudson.model.Descriptor.FormException;
import hudson.model.Failure;
import hudson.model.Hudson;
import hudson.model.Label;
import hudson.model.Node;
import hudson.model.Saveable;
import hudson.model.TaskListener;
import hudson.model.labels.LabelAtom;
import hudson.model.listeners.SaveableListener;
import hudson.plugins.ec2.util.AmazonEC2Factory;
import hudson.plugins.ec2.util.DeviceMappingParser;
import hudson.plugins.ec2.util.EC2AgentConfig;
import hudson.plugins.ec2.util.EC2AgentFactory;
import hudson.plugins.ec2.util.InstanceTypeCompat;
import hudson.plugins.ec2.util.KeyPair;
import hudson.plugins.ec2.util.MinimumInstanceChecker;
import hudson.plugins.ec2.util.MinimumNumberOfInstancesTimeRangeConfig;
import hudson.security.Permission;
import hudson.slaves.Cloud;
import hudson.slaves.NodeProperty;
import hudson.slaves.NodePropertyDescriptor;
import hudson.util.DescribableList;
import hudson.util.FormApply;
import hudson.util.FormValidation;
import hudson.util.HttpResponses;
import hudson.util.ListBoxModel;
import hudson.util.Secret;
import jakarta.servlet.ServletException;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import jenkins.model.Jenkins;
import jenkins.model.JenkinsLocationConfiguration;
import jenkins.slaves.iterators.api.NodeIterator;
import jenkins.util.SystemProperties;
import org.kohsuke.accmod.Restricted;
import org.kohsuke.accmod.restrictions.NoExternalUse;
import org.kohsuke.stapler.AncestorInPath;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.HttpResponse;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.Stapler;
import org.kohsuke.stapler.StaplerRequest2;
import org.kohsuke.stapler.interceptor.RequirePOST;
import org.kohsuke.stapler.verb.POST;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.BlockDeviceMapping;
import software.amazon.awssdk.services.ec2.model.CancelSpotInstanceRequestsRequest;
import software.amazon.awssdk.services.ec2.model.CpuOptionsRequest;
import software.amazon.awssdk.services.ec2.model.CreateTagsRequest;
import software.amazon.awssdk.services.ec2.model.CreditSpecificationRequest;
import software.amazon.awssdk.services.ec2.model.DescribeImagesRequest;
import software.amazon.awssdk.services.ec2.model.DescribeInstanceTypesRequest;
import software.amazon.awssdk.services.ec2.model.DescribeInstanceTypesResponse;
import software.amazon.awssdk.services.ec2.model.DescribeInstancesRequest;
import software.amazon.awssdk.services.ec2.model.DescribeInstancesResponse;
import software.amazon.awssdk.services.ec2.model.DescribeSecurityGroupsRequest;
import software.amazon.awssdk.services.ec2.model.DescribeSecurityGroupsResponse;
import software.amazon.awssdk.services.ec2.model.DescribeSpotInstanceRequestsRequest;
import software.amazon.awssdk.services.ec2.model.DescribeSubnetsRequest;
import software.amazon.awssdk.services.ec2.model.DescribeSubnetsResponse;
import software.amazon.awssdk.services.ec2.model.DeviceType;
import software.amazon.awssdk.services.ec2.model.EbsBlockDevice;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.EnclaveOptionsRequest;
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.ec2.model.HttpTokensState;
import software.amazon.awssdk.services.ec2.model.IamInstanceProfileSpecification;
import software.amazon.awssdk.services.ec2.model.Image;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.ec2.model.InstanceMarketOptionsRequest;
import software.amazon.awssdk.services.ec2.model.InstanceMetadataEndpointState;
import software.amazon.awssdk.services.ec2.model.InstanceMetadataOptionsRequest;
import software.amazon.awssdk.services.ec2.model.InstanceNetworkInterfaceSpecification;
import software.amazon.awssdk.services.ec2.model.InstanceStateName;
import software.amazon.awssdk.services.ec2.model.InstanceType;
import software.amazon.awssdk.services.ec2.model.InstanceTypeHypervisor;
import software.amazon.awssdk.services.ec2.model.InstanceTypeInfo;
import software.amazon.awssdk.services.ec2.model.MarketType;
import software.amazon.awssdk.services.ec2.model.NestedVirtualizationSpecification;
import software.amazon.awssdk.services.ec2.model.NitroEnclavesSupport;
import software.amazon.awssdk.services.ec2.model.Placement;
import software.amazon.awssdk.services.ec2.model.RequestSpotInstancesRequest;
import software.amazon.awssdk.services.ec2.model.RequestSpotInstancesResponse;
import software.amazon.awssdk.services.ec2.model.RequestSpotLaunchSpecification;
import software.amazon.awssdk.services.ec2.model.Reservation;
import software.amazon.awssdk.services.ec2.model.ResourceType;
import software.amazon.awssdk.services.ec2.model.RunInstancesMonitoringEnabled;
import software.amazon.awssdk.services.ec2.model.RunInstancesRequest;
import software.amazon.awssdk.services.ec2.model.SecurityGroup;
import software.amazon.awssdk.services.ec2.model.ShutdownBehavior;
import software.amazon.awssdk.services.ec2.model.SpotInstanceRequest;
import software.amazon.awssdk.services.ec2.model.SpotMarketOptions;
import software.amazon.awssdk.services.ec2.model.SpotPlacement;
import software.amazon.awssdk.services.ec2.model.StartInstancesRequest;
import software.amazon.awssdk.services.ec2.model.StartInstancesResponse;
import software.amazon.awssdk.services.ec2.model.Subnet;
import software.amazon.awssdk.services.ec2.model.Tag;
import software.amazon.awssdk.services.ec2.model.TagSpecification;

/**
 * Template of {@link EC2AbstractSlave} to launch.
 *
 * @author Kohsuke Kawaguchi
 */
public class SlaveTemplate implements Describable<SlaveTemplate> {
    private static final Logger LOGGER = Logger.getLogger(SlaveTemplate.class.getName());

    private static final String EC2_RESOURCE_ID_DELIMETERS = "[\\s,;]+";

    /**
     * Default period, in milliseconds, during which a subnet is skipped by
     * {@link #chooseSubnetId()} after it reported an insufficient-capacity error
     * for this template's instance type.
     */
    static final long DEFAULT_SUBNET_CAPACITY_COOLDOWN_MILLIS = TimeUnit.MINUTES.toMillis(5);

    /**
     * How long (ms) a subnet is considered capacity-unavailable after an
     * insufficient-capacity error. Configurable via the system property
     * {@code hudson.plugins.ec2.SlaveTemplate.subnetCapacityCooldownMillis}.
     */
    private static final long SUBNET_CAPACITY_COOLDOWN_MILLIS = SystemProperties.getLong(
            SlaveTemplate.class.getName() + ".subnetCapacityCooldownMillis", DEFAULT_SUBNET_CAPACITY_COOLDOWN_MILLIS);

    /**
     * AWS {@code RunInstances} error codes that indicate the chosen subnet/AZ cannot
     * currently supply the requested instance type, so provisioning should try a
     * different subnet rather than fail.
     */
    private static final Set<String> INSUFFICIENT_CAPACITY_ERROR_CODES =
            Set.of("InsufficientInstanceCapacity", "InsufficientHostCapacity", "InsufficientReservedInstancesCapacity");

    /**
     * Carries the per-zone requests of a single launch, so a request spread over the zones costs
     * one round trip rather than one per zone. Unbounded and cached: the threads are only ever
     * waiting on EC2, there are at most as many at a time as a template has zones, and they are
     * wanted precisely during the bursts that a fixed pool would queue up.
     */
    private static final ExecutorService SUBNET_LAUNCH_EXECUTOR = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "EC2-subnet-launch");
        t.setDaemon(true);
        return t;
    });

    /**
     * Maps a subnet id to the epoch-millis timestamp until which the subnet should be
     * skipped because it recently reported insufficient capacity for this template's
     * instance type. Transient: cooldowns are best-effort and need not survive restarts.
     */
    private transient ConcurrentHashMap<String, Long> subnetCapacityCooldownUntil;

    /**
     * How long this template's image and the ids behind its security group names are reused before
     * being read from EC2 again. Configurable via the system property
     * {@code hudson.plugins.ec2.SlaveTemplate.launchPrerequisiteCacheTtlMillis}.
     */
    private static final long LAUNCH_PREREQUISITE_CACHE_TTL_MILLIS = SystemProperties.getLong(
            SlaveTemplate.class.getName() + ".launchPrerequisiteCacheTtlMillis", TimeUnit.MINUTES.toMillis(5));

    /**
     * The image this template launches. Transient: it is read back from EC2 after a restart, and is
     * only held to keep a describe-images off the front of every launch.
     */
    private transient ExpiringValue<Image> imageCache;

    /**
     * The security group ids this template launches with, by the subnet they were resolved for.
     * Which groups are usable depends on the subnet, so a zone may not borrow another zone's answer.
     */
    private transient ConcurrentHashMap<String, ExpiringValue<List<String>>> securityGroupIdCache;

    /** Clock used for cooldown bookkeeping. Overridable in tests via {@link #setClock(Clock)}. */
    private transient Clock clock;

    public String ami;

    public String description;

    private String name;

    public final String zone;

    public final SpotConfiguration spotConfig;

    public final String securityGroups;

    public final String remoteFS;

    public String type;

    public final boolean ebsOptimized;

    public final boolean monitoring;

    public final boolean t2Unlimited;

    public final String labels;

    public final Node.Mode mode;

    public final String initScript;

    public final String tmpDir;

    public final String userData;

    public final String numExecutors;

    public final String remoteAdmin;

    public String javaPath;

    public final String jvmopts;

    public final String subnetId;

    public final String idleTerminationMinutes;

    private boolean terminateIdleDuringShutdown;

    public final String iamInstanceProfile;

    public final boolean deleteRootOnTermination;

    public final boolean useEphemeralDevices;

    public final String customDeviceMapping;

    public int instanceCap;

    private final int minimumNumberOfInstances;

    private MinimumNumberOfInstancesTimeRangeConfig minimumNumberOfInstancesTimeRangeConfig;

    private final int minimumNumberOfSpareInstances;

    /**
     * Relative weight of this template when several templates match the same label and the cloud
     * has {@link EC2Cloud#isRoundRobinTemplatesByLabel()} enabled. Boxed so a configuration saved
     * before the field existed reads as unset and defaults to 1 rather than to 0, which would mean
     * "exclude from rotation".
     */
    private Integer hotSpareWeight;

    /**
     * Minutes to wait for an agent to come online after provisioning was requested. 0 disables the
     * grace period, which is the behaviour of configurations saved before it existed.
     */
    private int gracePeriodMinutes;

    /**
     * Whether an agent that is still offline when the grace period expires is discarded outright
     * rather than handed to the idle-termination clock.
     */
    private boolean discardAfterGracePeriod = true;

    public final boolean stopOnTerminate;

    private final List<EC2Tag> tags;

    public ConnectionStrategy connectionStrategy;

    public HostKeyVerificationStrategyEnum hostKeyVerificationStrategy;

    public AssociateIPStrategy associateIPStrategy;

    @Deprecated
    public transient boolean associatePublicIp;

    protected transient EC2Cloud parent;

    public AMITypeData amiType;

    public int launchTimeout;

    public boolean connectBySSHProcess;

    public int maxTotalUses;

    private boolean avoidUsingOrphanedNodes;

    private /* lazily initialized */ DescribableList<NodeProperty<?>, NodePropertyDescriptor> nodeProperties;

    public int nextSubnet;

    public String currentSubnetId;

    public Tenancy tenancy;

    public EbsEncryptRootVolume ebsEncryptRootVolume;

    private Boolean metadataSupported;

    private Boolean metadataEndpointEnabled;

    private Boolean metadataTokensRequired;

    private Integer metadataHopsLimit;

    private Boolean enclaveEnabled;

    private Boolean nestedVirtualizationEnabled;

    private transient /* almost final */ Set<LabelAtom> labelSet;

    private transient /* almost final */ Set<String> securityGroupSet;

    /* FIXME: Ideally these would be List<String>, but Jenkins currently
     * doesn't offer a usable way to represent those in forms. Instead
     * the values are interpreted as a comma separated list.
     *
     * https://issues.jenkins.io/browse/JENKINS-27901
     */
    @CheckForNull
    private String amiOwners;

    @CheckForNull
    private String amiUsers;

    @CheckForNull
    private List<EC2Filter> amiFilters;

    /*
     * Necessary to handle reading from old configurations. The UnixData object is created in readResolve()
     */
    @Deprecated
    public transient String sshPort;

    @Deprecated
    public transient String rootCommandPrefix;

    @Deprecated
    public transient String slaveCommandPrefix;

    @Deprecated
    public transient String slaveCommandSuffix;

    @Deprecated
    public boolean usePrivateDnsName;

    @Deprecated
    public boolean connectUsingPublicIp;

    @Deprecated
    public transient boolean useDedicatedTenancy;

    @DataBoundConstructor
    public SlaveTemplate(
            String ami,
            String zone,
            SpotConfiguration spotConfig,
            String securityGroups,
            String remoteFS,
            String type,
            boolean ebsOptimized,
            String labelString,
            Node.Mode mode,
            String description,
            String initScript,
            String tmpDir,
            String userData,
            String numExecutors,
            String remoteAdmin,
            AMITypeData amiType,
            String javaPath,
            String jvmopts,
            boolean stopOnTerminate,
            String subnetId,
            List<EC2Tag> tags,
            String idleTerminationMinutes,
            int minimumNumberOfInstances,
            int minimumNumberOfSpareInstances,
            String instanceCapStr,
            String iamInstanceProfile,
            boolean deleteRootOnTermination,
            boolean useEphemeralDevices,
            String launchTimeoutStr,
            AssociateIPStrategy associateIPStrategy,
            String customDeviceMapping,
            boolean connectBySSHProcess,
            boolean monitoring,
            boolean t2Unlimited,
            ConnectionStrategy connectionStrategy,
            int maxTotalUses,
            List<? extends NodeProperty<?>> nodeProperties,
            HostKeyVerificationStrategyEnum hostKeyVerificationStrategy,
            Tenancy tenancy,
            EbsEncryptRootVolume ebsEncryptRootVolume,
            Boolean metadataEndpointEnabled,
            Boolean metadataTokensRequired,
            Integer metadataHopsLimit,
            Boolean metadataSupported,
            Boolean enclaveEnabled) {

        if ((remoteAdmin != null && !remoteAdmin.isBlank())
                || (jvmopts != null && !jvmopts.isBlank())
                || (tmpDir != null && !tmpDir.isBlank())) {
            LOGGER.log(
                    Level.FINE,
                    "As remoteAdmin, jvmopts or tmpDir is not blank, we must ensure the user has ADMINISTER rights.");
            // Can be null during tests
            Jenkins j = Jenkins.getInstanceOrNull();
            if (j != null) {
                j.checkPermission(Jenkins.ADMINISTER);
            }
        }

        this.ami = ami;
        this.zone = zone;
        this.spotConfig = spotConfig;
        this.securityGroups = securityGroups;
        this.remoteFS = remoteFS;
        this.amiType = amiType;
        this.type =
                type != null && !type.isEmpty() ? InstanceTypeCompat.of(type).toString() : null;
        this.ebsOptimized = ebsOptimized;
        this.labels = Util.fixNull(labelString);
        this.mode = mode != null ? mode : Node.Mode.NORMAL;
        this.description = description;
        this.initScript = initScript;
        this.tmpDir = tmpDir;
        this.userData = userData == null ? "" : userData.trim();
        this.numExecutors = Util.fixNull(numExecutors).trim();
        this.remoteAdmin = remoteAdmin;

        if (javaPath != null && !javaPath.isBlank()) {
            this.javaPath = javaPath;
        } else {
            this.javaPath = EC2AbstractSlave.DEFAULT_JAVA_PATH;
        }

        this.jvmopts = jvmopts;
        this.stopOnTerminate = stopOnTerminate;
        this.subnetId = subnetId;
        this.tags = tags;
        this.idleTerminationMinutes = idleTerminationMinutes;
        this.connectionStrategy = connectionStrategy == null ? ConnectionStrategy.PRIVATE_IP : connectionStrategy;
        this.useDedicatedTenancy = tenancy == Tenancy.Dedicated;
        this.connectBySSHProcess = connectBySSHProcess;
        this.maxTotalUses = maxTotalUses;
        this.nodeProperties = new DescribableList<>(Saveable.NOOP, Util.fixNull(nodeProperties));
        this.monitoring = monitoring;
        this.nextSubnet = 0;

        this.usePrivateDnsName = this.connectionStrategy.equals(ConnectionStrategy.PRIVATE_DNS);
        this.connectUsingPublicIp = this.connectionStrategy.equals(ConnectionStrategy.PUBLIC_IP);

        this.minimumNumberOfInstances = minimumNumberOfInstances;
        this.minimumNumberOfSpareInstances = minimumNumberOfSpareInstances;

        if (null == instanceCapStr || instanceCapStr.isEmpty()) {
            this.instanceCap = Integer.MAX_VALUE;
        } else {
            this.instanceCap = Integer.parseInt(instanceCapStr);
        }

        try {
            this.launchTimeout = Integer.parseInt(launchTimeoutStr);
        } catch (NumberFormatException nfe) {
            this.launchTimeout = Integer.MAX_VALUE;
        }

        this.iamInstanceProfile = iamInstanceProfile;
        this.deleteRootOnTermination = deleteRootOnTermination;
        this.useEphemeralDevices = useEphemeralDevices;
        this.customDeviceMapping = customDeviceMapping;
        this.t2Unlimited = t2Unlimited;

        this.hostKeyVerificationStrategy = hostKeyVerificationStrategy != null
                ? hostKeyVerificationStrategy
                : HostKeyVerificationStrategyEnum.CHECK_NEW_SOFT;
        this.tenancy = tenancy != null ? tenancy : Tenancy.Default;
        this.ebsEncryptRootVolume = ebsEncryptRootVolume != null ? ebsEncryptRootVolume : EbsEncryptRootVolume.DEFAULT;
        this.metadataSupported =
                metadataSupported != null ? metadataSupported : EC2AbstractSlave.DEFAULT_METADATA_SUPPORTED;
        this.metadataEndpointEnabled = metadataEndpointEnabled != null
                ? metadataEndpointEnabled
                : EC2AbstractSlave.DEFAULT_METADATA_ENDPOINT_ENABLED;
        this.metadataTokensRequired = metadataTokensRequired != null
                ? metadataTokensRequired
                : EC2AbstractSlave.DEFAULT_METADATA_TOKENS_REQUIRED;
        this.metadataHopsLimit =
                metadataHopsLimit != null ? metadataHopsLimit : EC2AbstractSlave.DEFAULT_METADATA_HOPS_LIMIT;
        this.enclaveEnabled = enclaveEnabled != null ? enclaveEnabled : EC2AbstractSlave.DEFAULT_ENCLAVE_ENABLED;
        this.associateIPStrategy = associateIPStrategy != null ? associateIPStrategy : AssociateIPStrategy.DEFAULT;

        readResolve(); // initialize
    }

    @Deprecated
    public SlaveTemplate(
            String ami,
            String zone,
            SpotConfiguration spotConfig,
            String securityGroups,
            String remoteFS,
            String type,
            boolean ebsOptimized,
            String labelString,
            Node.Mode mode,
            String description,
            String initScript,
            String tmpDir,
            String userData,
            String numExecutors,
            String remoteAdmin,
            AMITypeData amiType,
            String javaPath,
            String jvmopts,
            boolean stopOnTerminate,
            String subnetId,
            List<EC2Tag> tags,
            String idleTerminationMinutes,
            int minimumNumberOfInstances,
            int minimumNumberOfSpareInstances,
            String instanceCapStr,
            String iamInstanceProfile,
            boolean deleteRootOnTermination,
            boolean useEphemeralDevices,
            String launchTimeoutStr,
            boolean associatePublicIp,
            String customDeviceMapping,
            boolean connectBySSHProcess,
            boolean monitoring,
            boolean t2Unlimited,
            ConnectionStrategy connectionStrategy,
            int maxTotalUses,
            List<? extends NodeProperty<?>> nodeProperties,
            HostKeyVerificationStrategyEnum hostKeyVerificationStrategy,
            Tenancy tenancy,
            EbsEncryptRootVolume ebsEncryptRootVolume,
            Boolean metadataEndpointEnabled,
            Boolean metadataTokensRequired,
            Integer metadataHopsLimit,
            Boolean metadataSupported,
            Boolean enclaveEnabled) {
        this(
                ami,
                zone,
                spotConfig,
                securityGroups,
                remoteFS,
                InstanceType.fromValue(type.toString()).toString(),
                ebsOptimized,
                labelString,
                mode,
                description,
                initScript,
                tmpDir,
                userData,
                numExecutors,
                remoteAdmin,
                amiType,
                javaPath,
                jvmopts,
                stopOnTerminate,
                subnetId,
                tags,
                idleTerminationMinutes,
                minimumNumberOfInstances,
                minimumNumberOfSpareInstances,
                instanceCapStr,
                iamInstanceProfile,
                deleteRootOnTermination,
                useEphemeralDevices,
                launchTimeoutStr,
                AssociateIPStrategy.backwardsCompatible(associatePublicIp),
                customDeviceMapping,
                connectBySSHProcess,
                monitoring,
                t2Unlimited,
                connectionStrategy,
                maxTotalUses,
                nodeProperties,
                hostKeyVerificationStrategy,
                tenancy,
                ebsEncryptRootVolume,
                metadataEndpointEnabled,
                metadataTokensRequired,
                metadataHopsLimit,
                metadataSupported,
                enclaveEnabled);
    }

    @Deprecated
    public SlaveTemplate(
            String ami,
            String zone,
            SpotConfiguration spotConfig,
            String securityGroups,
            String remoteFS,
            com.amazonaws.services.ec2.model.InstanceType type,
            boolean ebsOptimized,
            String labelString,
            Node.Mode mode,
            String description,
            String initScript,
            String tmpDir,
            String userData,
            String numExecutors,
            String remoteAdmin,
            AMITypeData amiType,
            String javaPath,
            String jvmopts,
            boolean stopOnTerminate,
            String subnetId,
            List<EC2Tag> tags,
            String idleTerminationMinutes,
            int minimumNumberOfInstances,
            int minimumNumberOfSpareInstances,
            String instanceCapStr,
            String iamInstanceProfile,
            boolean deleteRootOnTermination,
            boolean useEphemeralDevices,
            String launchTimeoutStr,
            boolean associatePublicIp,
            String customDeviceMapping,
            boolean connectBySSHProcess,
            boolean monitoring,
            boolean t2Unlimited,
            ConnectionStrategy connectionStrategy,
            int maxTotalUses,
            List<? extends NodeProperty<?>> nodeProperties,
            HostKeyVerificationStrategyEnum hostKeyVerificationStrategy,
            Tenancy tenancy,
            EbsEncryptRootVolume ebsEncryptRootVolume,
            Boolean metadataEndpointEnabled,
            Boolean metadataTokensRequired,
            Integer metadataHopsLimit,
            Boolean metadataSupported) {
        this(
                ami,
                zone,
                spotConfig,
                securityGroups,
                remoteFS,
                InstanceType.fromValue(type.toString()).toString(),
                ebsOptimized,
                labelString,
                mode,
                description,
                initScript,
                tmpDir,
                userData,
                numExecutors,
                remoteAdmin,
                amiType,
                javaPath,
                jvmopts,
                stopOnTerminate,
                subnetId,
                tags,
                idleTerminationMinutes,
                minimumNumberOfInstances,
                minimumNumberOfSpareInstances,
                instanceCapStr,
                iamInstanceProfile,
                deleteRootOnTermination,
                useEphemeralDevices,
                launchTimeoutStr,
                associatePublicIp,
                customDeviceMapping,
                connectBySSHProcess,
                monitoring,
                t2Unlimited,
                connectionStrategy,
                maxTotalUses,
                nodeProperties,
                hostKeyVerificationStrategy,
                tenancy,
                ebsEncryptRootVolume,
                metadataEndpointEnabled,
                metadataTokensRequired,
                metadataHopsLimit,
                metadataSupported,
                EC2AbstractSlave.DEFAULT_ENCLAVE_ENABLED);
    }

    @Deprecated
    public SlaveTemplate(
            String ami,
            String zone,
            SpotConfiguration spotConfig,
            String securityGroups,
            String remoteFS,
            com.amazonaws.services.ec2.model.InstanceType type,
            boolean ebsOptimized,
            String labelString,
            Node.Mode mode,
            String description,
            String initScript,
            String tmpDir,
            String userData,
            String numExecutors,
            String remoteAdmin,
            AMITypeData amiType,
            String javaPath,
            String jvmopts,
            boolean stopOnTerminate,
            String subnetId,
            List<EC2Tag> tags,
            String idleTerminationMinutes,
            int minimumNumberOfInstances,
            int minimumNumberOfSpareInstances,
            String instanceCapStr,
            String iamInstanceProfile,
            boolean deleteRootOnTermination,
            boolean useEphemeralDevices,
            String launchTimeoutStr,
            boolean associatePublicIp,
            String customDeviceMapping,
            boolean connectBySSHProcess,
            boolean monitoring,
            boolean t2Unlimited,
            ConnectionStrategy connectionStrategy,
            int maxTotalUses,
            List<? extends NodeProperty<?>> nodeProperties,
            HostKeyVerificationStrategyEnum hostKeyVerificationStrategy,
            Tenancy tenancy,
            EbsEncryptRootVolume ebsEncryptRootVolume,
            Boolean metadataSupported,
            Boolean metadataEndpointEnabled,
            Boolean metadataTokensRequired,
            Integer metadataHopsLimit) {
        this(
                ami,
                zone,
                spotConfig,
                securityGroups,
                remoteFS,
                InstanceType.fromValue(type.toString()).toString(),
                ebsOptimized,
                labelString,
                mode,
                description,
                initScript,
                tmpDir,
                userData,
                numExecutors,
                remoteAdmin,
                amiType,
                EC2AbstractSlave.DEFAULT_JAVA_PATH,
                jvmopts,
                stopOnTerminate,
                subnetId,
                tags,
                idleTerminationMinutes,
                minimumNumberOfInstances,
                minimumNumberOfSpareInstances,
                instanceCapStr,
                iamInstanceProfile,
                deleteRootOnTermination,
                useEphemeralDevices,
                launchTimeoutStr,
                associatePublicIp,
                customDeviceMapping,
                connectBySSHProcess,
                monitoring,
                t2Unlimited,
                connectionStrategy,
                maxTotalUses,
                nodeProperties,
                hostKeyVerificationStrategy,
                tenancy,
                null,
                metadataEndpointEnabled,
                metadataTokensRequired,
                metadataHopsLimit,
                EC2AbstractSlave.DEFAULT_METADATA_SUPPORTED,
                EC2AbstractSlave.DEFAULT_ENCLAVE_ENABLED);
    }

    @Deprecated
    public SlaveTemplate(
            String ami,
            String zone,
            SpotConfiguration spotConfig,
            String securityGroups,
            String remoteFS,
            com.amazonaws.services.ec2.model.InstanceType type,
            boolean ebsOptimized,
            String labelString,
            Node.Mode mode,
            String description,
            String initScript,
            String tmpDir,
            String userData,
            String numExecutors,
            String remoteAdmin,
            AMITypeData amiType,
            String jvmopts,
            boolean stopOnTerminate,
            String subnetId,
            List<EC2Tag> tags,
            String idleTerminationMinutes,
            int minimumNumberOfInstances,
            int minimumNumberOfSpareInstances,
            String instanceCapStr,
            String iamInstanceProfile,
            boolean deleteRootOnTermination,
            boolean useEphemeralDevices,
            String launchTimeoutStr,
            boolean associatePublicIp,
            String customDeviceMapping,
            boolean connectBySSHProcess,
            boolean monitoring,
            boolean t2Unlimited,
            ConnectionStrategy connectionStrategy,
            int maxTotalUses,
            List<? extends NodeProperty<?>> nodeProperties,
            HostKeyVerificationStrategyEnum hostKeyVerificationStrategy,
            Tenancy tenancy,
            EbsEncryptRootVolume ebsEncryptRootVolume) {
        this(
                ami,
                zone,
                spotConfig,
                securityGroups,
                remoteFS,
                InstanceType.fromValue(type.toString()).toString(),
                ebsOptimized,
                labelString,
                mode,
                description,
                initScript,
                tmpDir,
                userData,
                numExecutors,
                remoteAdmin,
                amiType,
                EC2AbstractSlave.DEFAULT_JAVA_PATH,
                jvmopts,
                stopOnTerminate,
                subnetId,
                tags,
                idleTerminationMinutes,
                minimumNumberOfInstances,
                minimumNumberOfSpareInstances,
                instanceCapStr,
                iamInstanceProfile,
                deleteRootOnTermination,
                useEphemeralDevices,
                launchTimeoutStr,
                associatePublicIp,
                customDeviceMapping,
                connectBySSHProcess,
                monitoring,
                t2Unlimited,
                connectionStrategy,
                maxTotalUses,
                nodeProperties,
                hostKeyVerificationStrategy,
                tenancy,
                null,
                EC2AbstractSlave.DEFAULT_METADATA_ENDPOINT_ENABLED,
                EC2AbstractSlave.DEFAULT_METADATA_TOKENS_REQUIRED,
                EC2AbstractSlave.DEFAULT_METADATA_HOPS_LIMIT,
                EC2AbstractSlave.DEFAULT_METADATA_SUPPORTED,
                EC2AbstractSlave.DEFAULT_ENCLAVE_ENABLED);
    }

    @Deprecated
    public SlaveTemplate(
            String ami,
            String zone,
            SpotConfiguration spotConfig,
            String securityGroups,
            String remoteFS,
            com.amazonaws.services.ec2.model.InstanceType type,
            boolean ebsOptimized,
            String labelString,
            Node.Mode mode,
            String description,
            String initScript,
            String tmpDir,
            String userData,
            String numExecutors,
            String remoteAdmin,
            AMITypeData amiType,
            String jvmopts,
            boolean stopOnTerminate,
            String subnetId,
            List<EC2Tag> tags,
            String idleTerminationMinutes,
            int minimumNumberOfInstances,
            int minimumNumberOfSpareInstances,
            String instanceCapStr,
            String iamInstanceProfile,
            boolean deleteRootOnTermination,
            boolean useEphemeralDevices,
            String launchTimeoutStr,
            boolean associatePublicIp,
            String customDeviceMapping,
            boolean connectBySSHProcess,
            boolean monitoring,
            boolean t2Unlimited,
            ConnectionStrategy connectionStrategy,
            int maxTotalUses,
            List<? extends NodeProperty<?>> nodeProperties,
            HostKeyVerificationStrategyEnum hostKeyVerificationStrategy,
            Tenancy tenancy) {
        this(
                ami,
                zone,
                spotConfig,
                securityGroups,
                remoteFS,
                type,
                ebsOptimized,
                labelString,
                mode,
                description,
                initScript,
                tmpDir,
                userData,
                numExecutors,
                remoteAdmin,
                amiType,
                jvmopts,
                stopOnTerminate,
                subnetId,
                tags,
                idleTerminationMinutes,
                minimumNumberOfInstances,
                minimumNumberOfSpareInstances,
                instanceCapStr,
                iamInstanceProfile,
                deleteRootOnTermination,
                useEphemeralDevices,
                launchTimeoutStr,
                associatePublicIp,
                customDeviceMapping,
                connectBySSHProcess,
                monitoring,
                t2Unlimited,
                connectionStrategy,
                maxTotalUses,
                nodeProperties,
                hostKeyVerificationStrategy,
                tenancy,
                null);
    }

    @Deprecated
    public SlaveTemplate(
            String ami,
            String zone,
            SpotConfiguration spotConfig,
            String securityGroups,
            String remoteFS,
            com.amazonaws.services.ec2.model.InstanceType type,
            boolean ebsOptimized,
            String labelString,
            Node.Mode mode,
            String description,
            String initScript,
            String tmpDir,
            String userData,
            String numExecutors,
            String remoteAdmin,
            AMITypeData amiType,
            String jvmopts,
            boolean stopOnTerminate,
            String subnetId,
            List<EC2Tag> tags,
            String idleTerminationMinutes,
            int minimumNumberOfInstances,
            int minimumNumberOfSpareInstances,
            String instanceCapStr,
            String iamInstanceProfile,
            boolean deleteRootOnTermination,
            boolean useEphemeralDevices,
            boolean useDedicatedTenancy,
            String launchTimeoutStr,
            boolean associatePublicIp,
            String customDeviceMapping,
            boolean connectBySSHProcess,
            boolean monitoring,
            boolean t2Unlimited,
            ConnectionStrategy connectionStrategy,
            int maxTotalUses,
            List<? extends NodeProperty<?>> nodeProperties,
            HostKeyVerificationStrategyEnum hostKeyVerificationStrategy) {
        this(
                ami,
                zone,
                spotConfig,
                securityGroups,
                remoteFS,
                type,
                ebsOptimized,
                labelString,
                mode,
                description,
                initScript,
                tmpDir,
                userData,
                numExecutors,
                remoteAdmin,
                amiType,
                jvmopts,
                stopOnTerminate,
                subnetId,
                tags,
                idleTerminationMinutes,
                minimumNumberOfInstances,
                minimumNumberOfSpareInstances,
                instanceCapStr,
                iamInstanceProfile,
                deleteRootOnTermination,
                useEphemeralDevices,
                launchTimeoutStr,
                associatePublicIp,
                customDeviceMapping,
                connectBySSHProcess,
                monitoring,
                t2Unlimited,
                connectionStrategy,
                maxTotalUses,
                nodeProperties,
                hostKeyVerificationStrategy,
                Tenancy.backwardsCompatible(useDedicatedTenancy));
    }

    @Deprecated
    public SlaveTemplate(
            String ami,
            String zone,
            SpotConfiguration spotConfig,
            String securityGroups,
            String remoteFS,
            com.amazonaws.services.ec2.model.InstanceType type,
            boolean ebsOptimized,
            String labelString,
            Node.Mode mode,
            String description,
            String initScript,
            String tmpDir,
            String userData,
            String numExecutors,
            String remoteAdmin,
            AMITypeData amiType,
            String jvmopts,
            boolean stopOnTerminate,
            String subnetId,
            List<EC2Tag> tags,
            String idleTerminationMinutes,
            int minimumNumberOfInstances,
            int minimumNumberOfSpareInstances,
            String instanceCapStr,
            String iamInstanceProfile,
            boolean deleteRootOnTermination,
            boolean useEphemeralDevices,
            boolean useDedicatedTenancy,
            String launchTimeoutStr,
            boolean associatePublicIp,
            String customDeviceMapping,
            boolean connectBySSHProcess,
            boolean monitoring,
            boolean t2Unlimited,
            ConnectionStrategy connectionStrategy,
            int maxTotalUses,
            List<? extends NodeProperty<?>> nodeProperties) {
        this(
                ami,
                zone,
                spotConfig,
                securityGroups,
                remoteFS,
                type,
                ebsOptimized,
                labelString,
                mode,
                description,
                initScript,
                tmpDir,
                userData,
                numExecutors,
                remoteAdmin,
                amiType,
                jvmopts,
                stopOnTerminate,
                subnetId,
                tags,
                idleTerminationMinutes,
                minimumNumberOfInstances,
                minimumNumberOfSpareInstances,
                instanceCapStr,
                iamInstanceProfile,
                deleteRootOnTermination,
                useEphemeralDevices,
                useDedicatedTenancy,
                launchTimeoutStr,
                associatePublicIp,
                customDeviceMapping,
                connectBySSHProcess,
                monitoring,
                t2Unlimited,
                connectionStrategy,
                maxTotalUses,
                nodeProperties,
                null);
    }

    @Deprecated
    public SlaveTemplate(
            String ami,
            String zone,
            SpotConfiguration spotConfig,
            String securityGroups,
            String remoteFS,
            com.amazonaws.services.ec2.model.InstanceType type,
            boolean ebsOptimized,
            String labelString,
            Node.Mode mode,
            String description,
            String initScript,
            String tmpDir,
            String userData,
            String numExecutors,
            String remoteAdmin,
            AMITypeData amiType,
            String jvmopts,
            boolean stopOnTerminate,
            String subnetId,
            List<EC2Tag> tags,
            String idleTerminationMinutes,
            int minimumNumberOfInstances,
            String instanceCapStr,
            String iamInstanceProfile,
            boolean deleteRootOnTermination,
            boolean useEphemeralDevices,
            boolean useDedicatedTenancy,
            String launchTimeoutStr,
            boolean associatePublicIp,
            String customDeviceMapping,
            boolean connectBySSHProcess,
            boolean monitoring,
            boolean t2Unlimited,
            ConnectionStrategy connectionStrategy,
            int maxTotalUses,
            List<? extends NodeProperty<?>> nodeProperties) {
        this(
                ami,
                zone,
                spotConfig,
                securityGroups,
                remoteFS,
                type,
                ebsOptimized,
                labelString,
                mode,
                description,
                initScript,
                tmpDir,
                userData,
                numExecutors,
                remoteAdmin,
                amiType,
                jvmopts,
                stopOnTerminate,
                subnetId,
                tags,
                idleTerminationMinutes,
                minimumNumberOfInstances,
                0,
                instanceCapStr,
                iamInstanceProfile,
                deleteRootOnTermination,
                useEphemeralDevices,
                useDedicatedTenancy,
                launchTimeoutStr,
                associatePublicIp,
                customDeviceMapping,
                connectBySSHProcess,
                monitoring,
                t2Unlimited,
                connectionStrategy,
                maxTotalUses,
                nodeProperties);
    }

    @Deprecated
    public SlaveTemplate(
            String ami,
            String zone,
            SpotConfiguration spotConfig,
            String securityGroups,
            String remoteFS,
            com.amazonaws.services.ec2.model.InstanceType type,
            boolean ebsOptimized,
            String labelString,
            Node.Mode mode,
            String description,
            String initScript,
            String tmpDir,
            String userData,
            String numExecutors,
            String remoteAdmin,
            AMITypeData amiType,
            String jvmopts,
            boolean stopOnTerminate,
            String subnetId,
            List<EC2Tag> tags,
            String idleTerminationMinutes,
            int minimumNumberOfInstances,
            String instanceCapStr,
            String iamInstanceProfile,
            boolean deleteRootOnTermination,
            boolean useEphemeralDevices,
            boolean useDedicatedTenancy,
            String launchTimeoutStr,
            boolean associatePublicIp,
            String customDeviceMapping,
            boolean connectBySSHProcess,
            boolean monitoring,
            boolean t2Unlimited,
            ConnectionStrategy connectionStrategy,
            int maxTotalUses) {
        this(
                ami,
                zone,
                spotConfig,
                securityGroups,
                remoteFS,
                type,
                ebsOptimized,
                labelString,
                mode,
                description,
                initScript,
                tmpDir,
                userData,
                numExecutors,
                remoteAdmin,
                amiType,
                jvmopts,
                stopOnTerminate,
                subnetId,
                tags,
                idleTerminationMinutes,
                minimumNumberOfInstances,
                instanceCapStr,
                iamInstanceProfile,
                deleteRootOnTermination,
                useEphemeralDevices,
                useDedicatedTenancy,
                launchTimeoutStr,
                associatePublicIp,
                customDeviceMapping,
                connectBySSHProcess,
                monitoring,
                t2Unlimited,
                connectionStrategy,
                maxTotalUses,
                Collections.emptyList());
    }

    @Deprecated
    public SlaveTemplate(
            String ami,
            String zone,
            SpotConfiguration spotConfig,
            String securityGroups,
            String remoteFS,
            com.amazonaws.services.ec2.model.InstanceType type,
            boolean ebsOptimized,
            String labelString,
            Node.Mode mode,
            String description,
            String initScript,
            String tmpDir,
            String userData,
            String numExecutors,
            String remoteAdmin,
            AMITypeData amiType,
            String jvmopts,
            boolean stopOnTerminate,
            String subnetId,
            List<EC2Tag> tags,
            String idleTerminationMinutes,
            String instanceCapStr,
            String iamInstanceProfile,
            boolean deleteRootOnTermination,
            boolean useEphemeralDevices,
            boolean useDedicatedTenancy,
            String launchTimeoutStr,
            boolean associatePublicIp,
            String customDeviceMapping,
            boolean connectBySSHProcess,
            boolean monitoring,
            boolean t2Unlimited,
            ConnectionStrategy connectionStrategy,
            int maxTotalUses) {
        this(
                ami,
                zone,
                spotConfig,
                securityGroups,
                remoteFS,
                type,
                ebsOptimized,
                labelString,
                mode,
                description,
                initScript,
                tmpDir,
                userData,
                numExecutors,
                remoteAdmin,
                amiType,
                jvmopts,
                stopOnTerminate,
                subnetId,
                tags,
                idleTerminationMinutes,
                0,
                instanceCapStr,
                iamInstanceProfile,
                deleteRootOnTermination,
                useEphemeralDevices,
                useDedicatedTenancy,
                launchTimeoutStr,
                associatePublicIp,
                customDeviceMapping,
                connectBySSHProcess,
                monitoring,
                t2Unlimited,
                connectionStrategy,
                maxTotalUses);
    }

    @Deprecated
    public SlaveTemplate(
            String ami,
            String zone,
            SpotConfiguration spotConfig,
            String securityGroups,
            String remoteFS,
            com.amazonaws.services.ec2.model.InstanceType type,
            boolean ebsOptimized,
            String labelString,
            Node.Mode mode,
            String description,
            String initScript,
            String tmpDir,
            String userData,
            String numExecutors,
            String remoteAdmin,
            AMITypeData amiType,
            String jvmopts,
            boolean stopOnTerminate,
            String subnetId,
            List<EC2Tag> tags,
            String idleTerminationMinutes,
            boolean usePrivateDnsName,
            String instanceCapStr,
            String iamInstanceProfile,
            boolean deleteRootOnTermination,
            boolean useEphemeralDevices,
            boolean useDedicatedTenancy,
            String launchTimeoutStr,
            boolean associatePublicIp,
            String customDeviceMapping,
            boolean connectBySSHProcess,
            boolean connectUsingPublicIp,
            boolean monitoring,
            boolean t2Unlimited) {
        this(
                ami,
                zone,
                spotConfig,
                securityGroups,
                remoteFS,
                type,
                ebsOptimized,
                labelString,
                mode,
                description,
                initScript,
                tmpDir,
                userData,
                numExecutors,
                remoteAdmin,
                amiType,
                jvmopts,
                stopOnTerminate,
                subnetId,
                tags,
                idleTerminationMinutes,
                instanceCapStr,
                iamInstanceProfile,
                deleteRootOnTermination,
                useEphemeralDevices,
                useDedicatedTenancy,
                launchTimeoutStr,
                associatePublicIp,
                customDeviceMapping,
                connectBySSHProcess,
                monitoring,
                t2Unlimited,
                ConnectionStrategy.backwardsCompatible(usePrivateDnsName, connectUsingPublicIp, associatePublicIp),
                -1);
    }

    @Deprecated
    public SlaveTemplate(
            String ami,
            String zone,
            SpotConfiguration spotConfig,
            String securityGroups,
            String remoteFS,
            com.amazonaws.services.ec2.model.InstanceType type,
            boolean ebsOptimized,
            String labelString,
            Node.Mode mode,
            String description,
            String initScript,
            String tmpDir,
            String userData,
            String numExecutors,
            String remoteAdmin,
            AMITypeData amiType,
            String jvmopts,
            boolean stopOnTerminate,
            String subnetId,
            List<EC2Tag> tags,
            String idleTerminationMinutes,
            boolean usePrivateDnsName,
            String instanceCapStr,
            String iamInstanceProfile,
            boolean deleteRootOnTermination,
            boolean useEphemeralDevices,
            boolean useDedicatedTenancy,
            String launchTimeoutStr,
            boolean associatePublicIp,
            String customDeviceMapping,
            boolean connectBySSHProcess,
            boolean connectUsingPublicIp) {
        this(
                ami,
                zone,
                spotConfig,
                securityGroups,
                remoteFS,
                type,
                ebsOptimized,
                labelString,
                mode,
                description,
                initScript,
                tmpDir,
                userData,
                numExecutors,
                remoteAdmin,
                amiType,
                jvmopts,
                stopOnTerminate,
                subnetId,
                tags,
                idleTerminationMinutes,
                usePrivateDnsName,
                instanceCapStr,
                iamInstanceProfile,
                deleteRootOnTermination,
                useEphemeralDevices,
                useDedicatedTenancy,
                launchTimeoutStr,
                associatePublicIp,
                customDeviceMapping,
                connectBySSHProcess,
                connectUsingPublicIp,
                false,
                false);
    }

    @Deprecated
    public SlaveTemplate(
            String ami,
            String zone,
            SpotConfiguration spotConfig,
            String securityGroups,
            String remoteFS,
            com.amazonaws.services.ec2.model.InstanceType type,
            boolean ebsOptimized,
            String labelString,
            Node.Mode mode,
            String description,
            String initScript,
            String tmpDir,
            String userData,
            String numExecutors,
            String remoteAdmin,
            AMITypeData amiType,
            String jvmopts,
            boolean stopOnTerminate,
            String subnetId,
            List<EC2Tag> tags,
            String idleTerminationMinutes,
            boolean usePrivateDnsName,
            String instanceCapStr,
            String iamInstanceProfile,
            boolean useEphemeralDevices,
            boolean useDedicatedTenancy,
            String launchTimeoutStr,
            boolean associatePublicIp,
            String customDeviceMapping,
            boolean connectBySSHProcess) {
        this(
                ami,
                zone,
                spotConfig,
                securityGroups,
                remoteFS,
                type,
                ebsOptimized,
                labelString,
                mode,
                description,
                initScript,
                tmpDir,
                userData,
                numExecutors,
                remoteAdmin,
                amiType,
                jvmopts,
                stopOnTerminate,
                subnetId,
                tags,
                idleTerminationMinutes,
                usePrivateDnsName,
                instanceCapStr,
                iamInstanceProfile,
                false,
                useEphemeralDevices,
                useDedicatedTenancy,
                launchTimeoutStr,
                associatePublicIp,
                customDeviceMapping,
                connectBySSHProcess,
                false);
    }

    @Deprecated
    public SlaveTemplate(
            String ami,
            String zone,
            SpotConfiguration spotConfig,
            String securityGroups,
            String remoteFS,
            com.amazonaws.services.ec2.model.InstanceType type,
            boolean ebsOptimized,
            String labelString,
            Node.Mode mode,
            String description,
            String initScript,
            String tmpDir,
            String userData,
            String numExecutors,
            String remoteAdmin,
            AMITypeData amiType,
            String jvmopts,
            boolean stopOnTerminate,
            String subnetId,
            List<EC2Tag> tags,
            String idleTerminationMinutes,
            boolean usePrivateDnsName,
            String instanceCapStr,
            String iamInstanceProfile,
            boolean useEphemeralDevices,
            boolean useDedicatedTenancy,
            String launchTimeoutStr,
            boolean associatePublicIp,
            String customDeviceMapping) {
        this(
                ami,
                zone,
                spotConfig,
                securityGroups,
                remoteFS,
                type,
                ebsOptimized,
                labelString,
                mode,
                description,
                initScript,
                tmpDir,
                userData,
                numExecutors,
                remoteAdmin,
                amiType,
                jvmopts,
                stopOnTerminate,
                subnetId,
                tags,
                idleTerminationMinutes,
                usePrivateDnsName,
                instanceCapStr,
                iamInstanceProfile,
                useEphemeralDevices,
                useDedicatedTenancy,
                launchTimeoutStr,
                associatePublicIp,
                customDeviceMapping,
                false);
    }

    /**
     * Backward compatible constructor for reloading previous version data
     */
    public SlaveTemplate(
            String ami,
            String zone,
            SpotConfiguration spotConfig,
            String securityGroups,
            String remoteFS,
            String sshPort,
            com.amazonaws.services.ec2.model.InstanceType type,
            boolean ebsOptimized,
            String labelString,
            Node.Mode mode,
            String description,
            String initScript,
            String tmpDir,
            String userData,
            String numExecutors,
            String remoteAdmin,
            String rootCommandPrefix,
            String slaveCommandPrefix,
            String slaveCommandSuffix,
            String jvmopts,
            boolean stopOnTerminate,
            String subnetId,
            List<EC2Tag> tags,
            String idleTerminationMinutes,
            boolean usePrivateDnsName,
            String instanceCapStr,
            String iamInstanceProfile,
            boolean useEphemeralDevices,
            String launchTimeoutStr) {
        this(
                ami,
                zone,
                spotConfig,
                securityGroups,
                remoteFS,
                type,
                ebsOptimized,
                labelString,
                mode,
                description,
                initScript,
                tmpDir,
                userData,
                numExecutors,
                remoteAdmin,
                new UnixData(rootCommandPrefix, slaveCommandPrefix, slaveCommandSuffix, sshPort, null),
                jvmopts,
                stopOnTerminate,
                subnetId,
                tags,
                idleTerminationMinutes,
                usePrivateDnsName,
                instanceCapStr,
                iamInstanceProfile,
                useEphemeralDevices,
                false,
                launchTimeoutStr,
                false,
                null);
    }

    public boolean isConnectBySSHProcess() {
        // See
        // src/main/resources/hudson/plugins/ec2/SlaveTemplate/help-connectBySSHProcess.html
        return connectBySSHProcess;
    }

    public EC2Cloud getParent() {
        return parent;
    }

    public String getLabelString() {
        return labels;
    }

    public Node.Mode getMode() {
        return mode;
    }

    public String getDisplayName() {
        return String.format("EC2 (%s) - %s", parent.getDisplayName(), description);
    }

    public String getSlaveName(String instanceId) {
        final String agentName = String.format("%s (%s)", getDisplayName(), instanceId);
        try {
            Jenkins.checkGoodName(agentName);
            return agentName;
        } catch (Failure e) {
            return instanceId;
        }
    }

    public String getZone() {
        return zone;
    }

    public String getSecurityGroupString() {
        return securityGroups;
    }

    public Set<String> getSecurityGroupSet() {
        return securityGroupSet;
    }

    public Set<String> parseSecurityGroups() {
        if (securityGroups == null || securityGroups.trim().isEmpty()) {
            return Collections.emptySet();
        } else {
            return new HashSet<>(Arrays.asList(securityGroups.split("\\s*,\\s*")));
        }
    }

    public int getNumExecutors() {
        try {
            return Integer.parseInt(numExecutors);
        } catch (NumberFormatException e) {
            return EC2AbstractSlave.toNumExecutors(InstanceType.fromValue(type));
        }
    }

    public int getSshPort() {
        try {
            String sshPort = "";
            if (amiType.isSSHAgent()) {
                sshPort = ((SSHData) amiType).getSshPort();
            }
            return Integer.parseInt(sshPort);
        } catch (NumberFormatException e) {
            return 22;
        }
    }

    public String getRemoteAdmin() {
        return remoteAdmin;
    }

    public String getRootCommandPrefix() {
        return amiType.isSSHAgent() ? ((SSHData) amiType).getRootCommandPrefix() : "";
    }

    public String getSlaveCommandPrefix() {
        return amiType.isSSHAgent() ? ((SSHData) amiType).getSlaveCommandPrefix() : "";
    }

    public String getSlaveCommandSuffix() {
        return amiType.isSSHAgent() ? ((SSHData) amiType).getSlaveCommandSuffix() : "";
    }

    public String chooseSubnetId() {
        if (subnetId == null || subnetId.isBlank()) {
            return null;
        } else {
            String[] subnetIdList = getSubnetId().split(EC2_RESOURCE_ID_DELIMETERS);

            // Round-robin subnet selection, skipping any subnet currently in a capacity
            // cooldown (i.e. one that recently reported insufficient capacity for this
            // template's instance type).
            for (int i = 0; i < subnetIdList.length; i++) {
                String candidate = subnetIdList[nextSubnet];
                nextSubnet = (nextSubnet + 1) % subnetIdList.length;
                if (!isSubnetInCooldown(candidate)) {
                    currentSubnetId = candidate;
                    return currentSubnetId;
                }
            }

            // Every subnet is currently cooling down. Rather than refuse to provision,
            // fall back to plain round-robin so we still attempt a launch.
            currentSubnetId = subnetIdList[nextSubnet];
            nextSubnet = (nextSubnet + 1) % subnetIdList.length;
            return currentSubnetId;
        }
    }

    public String chooseSubnetId(boolean rotateSubnet) {
        if (rotateSubnet) {
            return chooseSubnetId();
        } else {
            return this.currentSubnetId;
        }
    }

    /**
     * @return the number of subnets configured for this template (0 if none).
     */
    int getSubnetCount() {
        if (subnetId == null || subnetId.isBlank()) {
            return 0;
        }
        return getSubnetId().split(EC2_RESOURCE_ID_DELIMETERS).length;
    }

    /**
     * @return every subnet this template may launch into, in configuration order, or empty if it is
     *     not restricted to any.
     */
    List<String> getAllSubnetIds() {
        if (subnetId == null || subnetId.isBlank()) {
            return Collections.emptyList();
        }
        return Arrays.stream(getSubnetId().split(EC2_RESOURCE_ID_DELIMETERS))
                .filter(id -> !id.isBlank())
                .collect(Collectors.toList());
    }

    private synchronized ConcurrentHashMap<String, Long> getSubnetCapacityCooldownMap() {
        if (subnetCapacityCooldownUntil == null) {
            subnetCapacityCooldownUntil = new ConcurrentHashMap<>();
        }
        return subnetCapacityCooldownUntil;
    }

    private synchronized ExpiringValue<Image> getImageCache() {
        if (imageCache == null) {
            imageCache = new ExpiringValue<>(LAUNCH_PREREQUISITE_CACHE_TTL_MILLIS);
        }
        return imageCache;
    }

    private synchronized ConcurrentHashMap<String, ExpiringValue<List<String>>> getSecurityGroupIdCache() {
        if (securityGroupIdCache == null) {
            securityGroupIdCache = new ConcurrentHashMap<>();
        }
        return securityGroupIdCache;
    }

    /**
     * @return the cache of security group ids resolved against one subnet, or against no subnet at
     *     all for a template that names none.
     */
    private ExpiringValue<List<String>> securityGroupIdsFor(@CheckForNull String subnet) {
        return getSecurityGroupIdCache()
                .computeIfAbsent(
                        subnet == null ? "" : subnet, key -> new ExpiringValue<>(LAUNCH_PREREQUISITE_CACHE_TTL_MILLIS));
    }

    /**
     * Drops everything read from EC2 that is held against this template, so the next launch reads
     * it again. For tests, and for a template whose configuration has just changed.
     */
    void clearLaunchPrerequisiteCache() {
        getImageCache().clear();
        getSecurityGroupIdCache().clear();
    }

    private synchronized Clock getClock() {
        if (clock == null) {
            clock = Clock.systemUTC();
        }
        return clock;
    }

    /**
     * Overrides the clock used for subnet cooldown bookkeeping. For tests only.
     */
    void setClock(Clock clock) {
        synchronized (this) {
            this.clock = clock;
        }
    }

    /**
     * Marks a subnet as temporarily unavailable because it reported insufficient
     * capacity for this template's instance type. The subnet will be skipped by
     * {@link #chooseSubnetId()} until the cooldown period elapses.
     */
    void markSubnetUnavailable(String subnet) {
        if (subnet == null || subnet.isBlank()) {
            return;
        }
        long until = getClock().millis() + SUBNET_CAPACITY_COOLDOWN_MILLIS;
        getSubnetCapacityCooldownMap().put(subnet, until);
        LOGGER.log(
                Level.FINE,
                () -> String.format(
                        "Marking subnet %s as capacity-unavailable for instance type %s until %d",
                        subnet, type, until));
    }

    /**
     * @return {@code true} if the subnet is currently in a capacity cooldown. Expired
     *     cooldowns are cleaned up as a side effect.
     */
    boolean isSubnetInCooldown(String subnet) {
        if (subnet == null) {
            return false;
        }
        Long until = getSubnetCapacityCooldownMap().get(subnet);
        if (until == null) {
            return false;
        }
        if (getClock().millis() >= until) {
            getSubnetCapacityCooldownMap().remove(subnet, until);
            return false;
        }
        return true;
    }

    /**
     * @return {@code true} if the given AWS error code indicates the subnet/AZ cannot
     *     currently supply the requested instance type.
     */
    static boolean isInsufficientCapacityError(String errorCode) {
        return errorCode != null && INSUFFICIENT_CAPACITY_ERROR_CODES.contains(errorCode);
    }

    public String getSubnetId() {
        return subnetId;
    }

    public String getCurrentSubnetId() {
        return currentSubnetId;
    }

    @Deprecated
    public boolean getAssociatePublicIp() {
        return AssociateIPStrategy.PUBLIC_IP == associateIPStrategy;
    }

    @Deprecated
    @DataBoundSetter
    public void setAssociatePublicIp(boolean associatePublicIp) {
        this.associatePublicIp = associatePublicIp;
        this.associateIPStrategy = AssociateIPStrategy.backwardsCompatible(associatePublicIp);
    }

    public AssociateIPStrategy getAssociateIPStrategy() {
        return associateIPStrategy;
    }

    @Deprecated
    @DataBoundSetter
    public void setConnectUsingPublicIp(boolean connectUsingPublicIp) {
        this.connectUsingPublicIp = connectUsingPublicIp;
        this.connectionStrategy = ConnectionStrategy.backwardsCompatible(
                this.usePrivateDnsName, this.connectUsingPublicIp, getAssociatePublicIp());
    }

    @Deprecated
    @DataBoundSetter
    public void setUsePrivateDnsName(boolean usePrivateDnsName) {
        this.usePrivateDnsName = usePrivateDnsName;
        this.connectionStrategy = ConnectionStrategy.backwardsCompatible(
                this.usePrivateDnsName, this.connectUsingPublicIp, getAssociatePublicIp());
    }

    @Deprecated
    public boolean getUsePrivateDnsName() {
        return usePrivateDnsName;
    }

    @Deprecated
    public boolean isConnectUsingPublicIp() {
        return connectUsingPublicIp;
    }

    public List<EC2Tag> getTags() {
        if (null == tags) {
            return null;
        }
        return Collections.unmodifiableList(tags);
    }

    public String getidleTerminationMinutes() {
        return idleTerminationMinutes;
    }

    public boolean getTerminateIdleDuringShutdown() {
        return terminateIdleDuringShutdown;
    }

    @DataBoundSetter
    public void setTerminateIdleDuringShutdown(boolean terminateIdleDuringShutdown) {
        this.terminateIdleDuringShutdown = terminateIdleDuringShutdown;
    }

    public Set<LabelAtom> getLabelSet() {
        if (labelSet == null) {
            labelSet = Label.parse(labels);
        }
        return labelSet;
    }

    public String getAmi() {
        return ami;
    }

    public void setAmi(String ami) {
        this.ami = ami;
    }

    public AMITypeData getAmiType() {
        return amiType;
    }

    public void setAmiType(AMITypeData amiType) {
        this.amiType = amiType;
    }

    public int getMinimumNumberOfInstances() {
        return minimumNumberOfInstances;
    }

    public int getMinimumNumberOfSpareInstances() {
        return minimumNumberOfSpareInstances;
    }

    /**
     * @return the relative weight of this template in the label rotation. Defaults to 1, giving
     *     plain round-robin. 0 excludes the template unless every other template in the group is in
     *     a capacity cooldown. A weight is a share of the requests, or a rank when the cloud has
     *     {@link EC2Cloud#isSaturateHighestWeightFirst()} enabled.
     */
    public int getHotSpareWeight() {
        return hotSpareWeight == null ? 1 : Math.max(0, hotSpareWeight);
    }

    @DataBoundSetter
    public void setHotSpareWeight(int hotSpareWeight) {
        this.hotSpareWeight = Math.max(0, hotSpareWeight);
    }

    /**
     * @return minutes an agent is given to come online before the grace period expires, or 0 when
     *     no grace period is configured on this template.
     */
    public int getGracePeriodMinutes() {
        return gracePeriodMinutes;
    }

    @DataBoundSetter
    public void setGracePeriodMinutes(int gracePeriodMinutes) {
        this.gracePeriodMinutes = Math.max(0, gracePeriodMinutes);
    }

    public boolean isDiscardAfterGracePeriod() {
        return discardAfterGracePeriod;
    }

    @DataBoundSetter
    public void setDiscardAfterGracePeriod(boolean discardAfterGracePeriod) {
        this.discardAfterGracePeriod = discardAfterGracePeriod;
    }

    public MinimumNumberOfInstancesTimeRangeConfig getMinimumNumberOfInstancesTimeRangeConfig() {
        return minimumNumberOfInstancesTimeRangeConfig;
    }

    @DataBoundSetter
    public void setMinimumNumberOfInstancesTimeRangeConfig(
            MinimumNumberOfInstancesTimeRangeConfig minimumNumberOfInstancesTimeRangeConfig) {
        this.minimumNumberOfInstancesTimeRangeConfig = minimumNumberOfInstancesTimeRangeConfig;
    }

    public int getInstanceCap() {
        return instanceCap;
    }

    public int getSpotBlockReservationDuration() {
        if (spotConfig == null) {
            return 0;
        }
        return spotConfig.getSpotBlockReservationDuration();
    }

    public String getSpotBlockReservationDurationStr() {
        if (spotConfig == null) {
            return "";
        } else {
            int dur = getSpotBlockReservationDuration();
            if (dur == 0) {
                return "";
            }
            return String.valueOf(getSpotBlockReservationDuration());
        }
    }

    public String getInstanceCapStr() {
        if (instanceCap == Integer.MAX_VALUE) {
            return "";
        } else {
            return String.valueOf(instanceCap);
        }
    }

    public String getSpotMaxBidPrice() {
        if (spotConfig == null) {
            return null;
        }
        return SpotConfiguration.normalizeBid(spotConfig.getSpotMaxBidPrice());
    }

    public String getIamInstanceProfile() {
        return iamInstanceProfile;
    }

    @DataBoundSetter
    public void setHostKeyVerificationStrategy(HostKeyVerificationStrategyEnum hostKeyVerificationStrategy) {
        this.hostKeyVerificationStrategy = (hostKeyVerificationStrategy != null)
                ? hostKeyVerificationStrategy
                : HostKeyVerificationStrategyEnum.CHECK_NEW_SOFT;
    }

    @NonNull
    public HostKeyVerificationStrategyEnum getHostKeyVerificationStrategy() {
        return hostKeyVerificationStrategy != null
                ? hostKeyVerificationStrategy
                : HostKeyVerificationStrategyEnum.CHECK_NEW_SOFT;
    }

    @CheckForNull
    public String getAmiOwners() {
        return amiOwners;
    }

    @DataBoundSetter
    public void setAmiOwners(String amiOwners) {
        this.amiOwners = amiOwners;
    }

    @CheckForNull
    public String getAmiUsers() {
        return amiUsers;
    }

    @DataBoundSetter
    public void setAmiUsers(String amiUsers) {
        this.amiUsers = amiUsers;
    }

    @CheckForNull
    public List<EC2Filter> getAmiFilters() {
        return amiFilters;
    }

    @DataBoundSetter
    public void setAmiFilters(List<EC2Filter> amiFilters) {
        this.amiFilters = amiFilters;
    }

    @DataBoundSetter
    public void setAvoidUsingOrphanedNodes(Boolean avoidUsingOrphanedNodes) {
        this.avoidUsingOrphanedNodes = avoidUsingOrphanedNodes;
    }

    public String getDescription() {
        return description;
    }

    /**
     * @return the name of the template, unique within its cloud, which its page's URL has
     */
    public String getName() {
        return name;
    }

    @DataBoundSetter
    public void setName(String name) {
        this.name = Util.fixEmptyAndTrim(name);
    }

    @NonNull
    public String getUrl() {
        return "template/" + Util.rawEncode(Util.fixNull(name)) + "/";
    }

    @POST
    public HttpResponse doConfigSubmit(StaplerRequest2 req, @AncestorInPath EC2Cloud cloud)
            throws IOException, ServletException, FormException {
        Jenkins j = Jenkins.get();
        j.checkPermission(Jenkins.ADMINISTER);
        SlaveTemplate newTemplate = getDescriptor().newInstance(req, req.getSubmittedForm());
        cloud.replaceTemplate(this, newTemplate);
        j.save();
        return FormApply.success("../../templates");
    }

    @POST
    public HttpResponse doDoDelete(@AncestorInPath EC2Cloud cloud) throws IOException {
        Jenkins j = Jenkins.get();
        j.checkPermission(Jenkins.ADMINISTER);
        cloud.removeTemplate(this);
        j.save();
        return HttpResponses.redirectTo("../../templates");
    }

    public String getType() {
        return type;
    }

    public String getRemoteFS() {
        return remoteFS;
    }

    public SpotConfiguration getSpotConfig() {
        return spotConfig;
    }

    public String getSecurityGroups() {
        return securityGroups;
    }

    public String getJavaPath() {
        return javaPath;
    }

    public String getJvmopts() {
        return jvmopts;
    }

    public boolean getStopOnTerminate() {
        return stopOnTerminate;
    }

    public String getIdleTerminationMinutes() {
        return idleTerminationMinutes;
    }

    public String getInitScript() {
        return initScript;
    }

    public String getTmpDir() {
        return tmpDir;
    }

    public String getUserData() {
        return userData;
    }

    public boolean getConnectBySSHProcess() {
        return connectBySSHProcess;
    }

    public boolean getConnectUsingPublicIp() {
        return connectUsingPublicIp;
    }

    public boolean getDeleteRootOnTermination() {
        return deleteRootOnTermination;
    }

    public boolean getUseEphemeralDevices() {
        return useEphemeralDevices;
    }

    public boolean getEbsOptimized() {
        return ebsOptimized;
    }

    public boolean getMonitoring() {
        return monitoring;
    }

    public boolean getT2Unlimited() {
        return t2Unlimited;
    }

    public EbsEncryptRootVolume getEbsEncryptRootVolume() {
        return ebsEncryptRootVolume;
    }

    public String getCustomDeviceMapping() {
        return customDeviceMapping;
    }

    public Tenancy getTenancy() {
        return tenancy;
    }

    public ConnectionStrategy getConnectionStrategy() {
        return connectionStrategy;
    }

    public boolean getUseDedicatedTenancy() {
        return useDedicatedTenancy;
    }

    public int getNextSubnet() {
        return nextSubnet;
    }

    @Override
    public String toString() {
        return "SlaveTemplate{" + "description='" + description + '\'' + ", labels='" + labels + '\'' + '}';
    }

    public int getMaxTotalUses() {
        return maxTotalUses;
    }

    public boolean isAvoidUsingOrphanedNodes() {
        return avoidUsingOrphanedNodes;
    }

    public boolean getAvoidUsingOrphanedNodes() {
        return avoidUsingOrphanedNodes;
    }

    public Boolean getMetadataSupported() {
        return metadataSupported;
    }

    public Boolean getMetadataEndpointEnabled() {
        return metadataEndpointEnabled;
    }

    public Boolean getMetadataTokensRequired() {
        return metadataTokensRequired;
    }

    public Integer getMetadataHopsLimit() {
        return metadataHopsLimit;
    }

    public Tenancy getTenancyAttribute() {
        return tenancy;
    }

    public Boolean getEnclaveEnabled() {
        return enclaveEnabled;
    }

    public boolean getNestedVirtualizationEnabled() {
        return nestedVirtualizationEnabled != null && nestedVirtualizationEnabled;
    }

    @DataBoundSetter
    public void setNestedVirtualizationEnabled(boolean nestedVirtualizationEnabled) {
        this.nestedVirtualizationEnabled = nestedVirtualizationEnabled;
    }

    public DescribableList<NodeProperty<?>, NodePropertyDescriptor> getNodeProperties() {
        return Objects.requireNonNull(nodeProperties);
    }

    public enum ProvisionOptions {
        ALLOW_CREATE,
        FORCE_CREATE
    }

    /**
     * Provisions a new EC2 agent or starts a previously stopped on-demand instance.
     *
     * @return always non-null. This needs to be then added to {@link Hudson#addNode(Node)}.
     */
    @NonNull
    public List<EC2AbstractSlave> provision(int number, EnumSet<ProvisionOptions> provisionOptions)
            throws SdkException, IOException {
        final Image image = getImage();
        if (this.spotConfig != null) {
            if (provisionOptions.contains(ProvisionOptions.ALLOW_CREATE)
                    || provisionOptions.contains(ProvisionOptions.FORCE_CREATE)) {
                return provisionSpot(image, number, provisionOptions);
            }
            return Collections.emptyList();
        }
        return provisionOndemand(image, number, provisionOptions);
    }

    /**
     * Safely we can pickup only instance that is not known by Jenkins at all.
     */
    private boolean checkInstance(Instance instance) {
        for (EC2AbstractSlave node : NodeIterator.nodes(EC2AbstractSlave.class)) {
            if ((node.getInstanceId().equals(instance.instanceId()))
                    && (!(instance.state().name().equals(InstanceStateName.STOPPED)))) {
                logInstanceCheck(
                        instance, ". false - found existing corresponding Jenkins agent: " + node.getInstanceId());
                return false;
            }
        }
        /*
         * Having no agent yet is not enough on its own. A launch attaches its agent some time after
         * EC2 reports the instance, and in that window the instance looks exactly like one nobody
         * wants. Adopting it would let requests running side by side take over each other's new
         * instances, so a burst of them would come away with a fraction of what it asked for.
         */
        if (getParent() != null && getParent().isClaimedByRecentLaunch(instance.instanceId())) {
            logInstanceCheck(instance, ". false - a launch in progress is still waiting to attach it");
            return false;
        }
        logInstanceCheck(instance, " true - Instance is not connected to Jenkins");
        return true;
    }

    private void logInstanceCheck(Instance instance, String message) {
        logProvisionInfo("checkInstance: " + instance.instanceId() + "." + message);
    }

    private boolean isSameIamInstanceProfile(Instance instance) {
        String iamProfile = getIamInstanceProfile();
        return (iamProfile == null || iamProfile.isBlank())
                || (instance.iamInstanceProfile() != null
                        && instance.iamInstanceProfile().arn().equals(iamProfile));
    }

    private boolean isTerminatingOrShuttindDown(InstanceStateName instanceStateName) {
        return instanceStateName.equals(InstanceStateName.TERMINATED)
                || instanceStateName.equals(InstanceStateName.SHUTTING_DOWN);
    }

    private void logProvisionInfo(String message) {
        LOGGER.info(this + ". " + message);
    }

    HashMap<RunInstancesRequest, List<Filter>> makeRunInstancesRequestAndFilters(Image image, int number, Ec2Client ec2)
            throws IOException {
        return makeRunInstancesRequestAndFilters(image, number, ec2, true);
    }

    @Deprecated
    HashMap<RunInstancesRequest, List<Filter>> makeRunInstancesRequestAndFilters(int number, Ec2Client ec2)
            throws IOException {
        return makeRunInstancesRequestAndFilters(getImage(), number, ec2);
    }

    HashMap<RunInstancesRequest, List<Filter>> makeRunInstancesRequestAndFilters(
            Image image, int number, Ec2Client ec2, boolean rotateSubnet) throws IOException {
        String imageId = image.imageId();
        RunInstancesRequest.Builder riRequestBuilder = RunInstancesRequest.builder()
                .imageId(image.imageId())
                .minCount(1)
                .maxCount(number)
                .instanceType(type)
                .ebsOptimized(ebsOptimized)
                .monitoring(RunInstancesMonitoringEnabled.builder()
                        .enabled(monitoring)
                        .build());

        if (t2Unlimited) {
            CreditSpecificationRequest creditRequest =
                    CreditSpecificationRequest.builder().cpuCredits("unlimited").build();
            riRequestBuilder.creditSpecification(creditRequest);
        }

        riRequestBuilder.blockDeviceMappings(getBlockDeviceMappings(image));

        if (stopOnTerminate) {
            riRequestBuilder.instanceInitiatedShutdownBehavior(ShutdownBehavior.STOP);
            logProvisionInfo("Setting Instance Initiated Shutdown Behavior : ShutdownBehavior.Stop");
        } else {
            riRequestBuilder.instanceInitiatedShutdownBehavior(ShutdownBehavior.TERMINATE);
            logProvisionInfo("Setting Instance Initiated Shutdown Behavior : ShutdownBehavior.Terminate");
        }

        List<Filter> diFilters = new ArrayList<>();
        diFilters.add(Filter.builder().name("image-id").values(imageId).build());
        diFilters.add(Filter.builder().name("instance-type").values(type).build());

        KeyPair keyPair = getKeyPair(ec2);
        if (keyPair == null) {
            logProvisionInfo("Could not retrieve a valid key pair.");
            return null;
        }
        riRequestBuilder.userData(Base64.getEncoder().encodeToString(userData.getBytes(StandardCharsets.UTF_8)));
        riRequestBuilder.keyName(keyPair.getKeyPairInfo().keyName());
        diFilters.add(Filter.builder()
                .name("key-name")
                .values(keyPair.getKeyPairInfo().keyName())
                .build());

        Placement.Builder placementBuilder = Placement.builder();
        String zone = getZone();
        if (zone != null && !zone.isBlank()) {
            if (getTenancyAttribute().equals(Tenancy.Dedicated)) {
                placementBuilder.tenancy("dedicated");
            }
            riRequestBuilder.placement(placementBuilder.build());
            diFilters.add(
                    Filter.builder().name("availability-zone").values(zone).build());
        }

        if (getTenancyAttribute().equals(Tenancy.Host)) {
            placementBuilder.tenancy("host");
            Placement placement = placementBuilder.build();
            riRequestBuilder.placement(placement);
            diFilters.add(Filter.builder()
                    .name("tenancy")
                    .values(placement.tenancyAsString())
                    .build());
        } else if (getTenancyAttribute().equals(Tenancy.Default)) {
            placementBuilder.tenancy("default");
            Placement placement = placementBuilder.build();
            riRequestBuilder.placement(placement);
            diFilters.add(Filter.builder()
                    .name("tenancy")
                    .values(placement.tenancyAsString())
                    .build());
        }

        String subnetId = chooseSubnetId(rotateSubnet);
        LOGGER.log(Level.FINE, () -> String.format("Chose subnetId %s", subnetId));

        InstanceNetworkInterfaceSpecification.Builder netBuilder = InstanceNetworkInterfaceSpecification.builder();
        if (subnetId != null && !subnetId.isBlank()) {
            netBuilder.subnetId(subnetId);

            diFilters.add(Filter.builder().name("subnet-id").values(subnetId).build());

            /*
             * If we have a subnet ID then we can only use VPC security groups
             */
            if (!getSecurityGroupSet().isEmpty()) {
                List<String> groupIds = getCachedEc2SecurityGroups(ec2);

                if (!groupIds.isEmpty()) {
                    netBuilder.groups(groupIds);

                    diFilters.add(Filter.builder()
                            .name("instance.group-id")
                            .values(groupIds)
                            .build());
                }
            }
        } else {
            List<String> groupIds = getCachedSecurityGroupIdsByName(ec2);
            netBuilder.groups(groupIds);

            if (!groupIds.isEmpty()) {
                diFilters.add(Filter.builder()
                        .name("instance.group-id")
                        .values(groupIds)
                        .build());
            }
        }

        switch (getAssociateIPStrategy()) {
            case PUBLIC_IP:
                netBuilder.associatePublicIpAddress(true);
                break;
            case PRIVATE_IP:
                netBuilder.associatePublicIpAddress(false);
                break;
            case SUBNET:
            case DEFAULT:
                break;
        }

        netBuilder.deviceIndex(0);
        riRequestBuilder.networkInterfaces(netBuilder.build());

        HashSet<Tag> instTags = buildTags(EC2Cloud.EC2_SLAVE_TYPE_DEMAND);
        for (Tag tag : instTags) {
            diFilters.add(Filter.builder()
                    .name("tag:" + tag.key())
                    .values(tag.value())
                    .build());
        }

        String iamProfile = getIamInstanceProfile();
        if (iamProfile != null && !iamProfile.isBlank()) {
            riRequestBuilder.iamInstanceProfile(
                    IamInstanceProfileSpecification.builder().arn(iamProfile).build());
        }

        List<TagSpecification> tagList = new ArrayList<>();
        tagList.add(TagSpecification.builder()
                .tags(instTags)
                .resourceType(ResourceType.INSTANCE)
                .build());
        tagList.add(TagSpecification.builder()
                .tags(instTags)
                .resourceType(ResourceType.VOLUME)
                .build());
        tagList.add(TagSpecification.builder()
                .tags(instTags)
                .resourceType(ResourceType.NETWORK_INTERFACE)
                .build());
        riRequestBuilder.tagSpecifications(tagList);

        if (metadataSupported) {
            InstanceMetadataOptionsRequest.Builder instanceMetadataOptionsRequestBuilder =
                    InstanceMetadataOptionsRequest.builder();
            instanceMetadataOptionsRequestBuilder.httpEndpoint(
                    metadataEndpointEnabled
                            ? InstanceMetadataEndpointState.ENABLED.toString()
                            : InstanceMetadataEndpointState.DISABLED.toString());
            instanceMetadataOptionsRequestBuilder.httpPutResponseHopLimit(
                    metadataHopsLimit == null ? EC2AbstractSlave.DEFAULT_METADATA_HOPS_LIMIT : metadataHopsLimit);
            instanceMetadataOptionsRequestBuilder.httpTokens(
                    metadataTokensRequired ? HttpTokensState.REQUIRED.toString() : HttpTokensState.OPTIONAL.toString());
            riRequestBuilder.metadataOptions(instanceMetadataOptionsRequestBuilder.build());
        }

        if (enclaveEnabled) {
            EnclaveOptionsRequest.Builder enclaveOptionsRequestBuilder =
                    EnclaveOptionsRequest.builder().enabled(true);
            riRequestBuilder.enclaveOptions(enclaveOptionsRequestBuilder.build());
        }

        if (getNestedVirtualizationEnabled()) {
            riRequestBuilder.cpuOptions(CpuOptionsRequest.builder()
                    .nestedVirtualization(NestedVirtualizationSpecification.ENABLED)
                    .build());
            logProvisionInfo("Setting CPU Options: NestedVirtualization=enabled");
        }

        HashMap<RunInstancesRequest, List<Filter>> ret = new HashMap<>();
        ret.put(riRequestBuilder.build(), diFilters);
        return ret;
    }

    @Deprecated
    HashMap<RunInstancesRequest, List<Filter>> makeRunInstancesRequestAndFilters(
            int number, Ec2Client ec2, boolean rotateSubnet) throws IOException {
        return makeRunInstancesRequestAndFilters(getImage(), number, ec2, rotateSubnet);
    }

    /**
     * Provisions an On-demand EC2 agent by launching a new instance or starting a previously-stopped instance.
     */
    private List<EC2AbstractSlave> provisionOndemand(
            Image image, int number, EnumSet<ProvisionOptions> provisionOptions) throws IOException {
        return provisionOndemand(image, number, provisionOptions, false, false);
    }

    /**
     * Provisions an On-demand EC2 agent by launching a new instance or starting a previously-stopped instance.
     */
    private List<EC2AbstractSlave> provisionOndemand(
            Image image,
            int number,
            EnumSet<ProvisionOptions> provisionOptions,
            boolean spotWithoutBidPrice,
            boolean fallbackSpotToOndemand)
            throws IOException {
        Ec2Client ec2 = getParent().connect();

        logProvisionInfo("Considering launching");
        HashMap<RunInstancesRequest, List<Filter>> runInstancesRequestFilterMap =
                makeRunInstancesRequestAndFilters(image, number, ec2);
        Map.Entry<RunInstancesRequest, List<Filter>> entry =
                runInstancesRequestFilterMap.entrySet().iterator().next();
        RunInstancesRequest riRequest = entry.getKey();
        List<Filter> diFilters = entry.getValue();

        DescribeInstancesRequest diRequest = DescribeInstancesRequest.builder()
                .filters(subnetFilterWidenedToTemplate(diFilters))
                .build();

        logProvisionInfo("Looking for existing instances with describe-instance: " + diRequest);

        DescribeInstancesResponse diResult = ec2.describeInstances(diRequest);
        List<Instance> orphansOrStopped = findOrphansOrStopped(diResult, number);
        if (avoidUsingOrphanedNodes) {
            /*
             * The setting is about not re-using an instance that has already served an agent: such
             * an instance may have run its build and, with single-use agents, be on its way down,
             * so meeting a request with it produces an agent that dies instead of one that works.
             *
             * It is not a reason to leave behind an instance that was launched and never claimed.
             * That one is capacity this cloud has already paid for and never used, and relaunching
             * rather than taking it over means paying twice and holding two places in the caps for
             * one agent.
             */
            orphansOrStopped = orphansOrStopped.stream()
                    .filter(SlaveTemplate::hasNeverCarriedAnAgent)
                    .collect(Collectors.toList());
        }

        if (orphansOrStopped.isEmpty()
                && !provisionOptions.contains(ProvisionOptions.FORCE_CREATE)
                && !provisionOptions.contains(ProvisionOptions.ALLOW_CREATE)) {
            logProvisionInfo("No existing instance found - but cannot create new instance");
            return null;
        }

        wakeOrphansOrStoppedUp(ec2, orphansOrStopped);

        if (orphansOrStopped.size() == number) {
            logProvisionInfo("Adopted " + orphansOrStopped.size() + " existing instance(s) without launching");
            return toSlaves(orphansOrStopped);
        }

        int countToCreate = number - orphansOrStopped.size();
        RunInstancesRequest.Builder riRequestBuilder = riRequest.toBuilder().maxCount(countToCreate);

        List<Instance> newInstances;
        if (spotWithoutBidPrice) {
            InstanceMarketOptionsRequest marketOptions = spotMarketOptions();
            riRequestBuilder.instanceMarketOptions(marketOptions);
            try {
                newInstances = runInstancesWithSubnetFailover(ec2, countToCreate, riRequestBuilder);
            } catch (Ec2Exception e) {
                newInstances = launchOndemandInstead(ec2, image, countToCreate, fallbackSpotToOndemand, e);
            }
        } else {
            newInstances = runInstancesWithSubnetFailover(ec2, countToCreate, riRequestBuilder);
        }
        // Have to create a new instance

        if (newInstances.isEmpty()) {
            logProvisionInfo("No new instances were created");
        }

        newInstances.addAll(orphansOrStopped);

        // Adopted instances need the same claim as launched ones: until an agent is on them they
        // still look unwanted, and a request running alongside would take them a second time.
        return toSlaves(claim(newInstances));
    }

    /**
     * Runs instances, moving to the next subnet when the one in hand cannot take the whole
     * request, and keeping whatever each subnet did supply.
     *
     * <p>An instance type in one subnet is a single capacity pool. A pool can refuse a request
     * outright, and it can also fill only part of it, because {@code RunInstances} launches as
     * many instances as it can between {@code minCount} and {@code maxCount} rather than failing.
     * Either way the rest of the request is asked of the next subnet, so a wide build reaches its
     * capacity in one request instead of one availability zone's worth per provisioning round.
     *
     * <p>A subnet that reports insufficient capacity is also put into a cooldown, so subsequent
     * rounds skip it. Up to one attempt per configured subnet is made. If every subnet refused and
     * nothing at all was launched, the last capacity exception is rethrown, which is what lets the
     * caller move the request on to the next template and demote this one.
     *
     * @param marketOptions the spot market options to re-apply when the request is rebuilt for the
     *     next subnet, or {@code null} for an on-demand launch. Rebuilding is what selects the
     *     next subnet, and it starts from a plain request, so without this a spot launch would
     *     quietly become an on-demand one on its second subnet.
     */
    private List<Instance> runInstancesWithSubnetFailover(
            Ec2Client ec2, int countToCreate, RunInstancesRequest.Builder initialBuilder) {
        List<String> subnets = getAllSubnetIds();
        RunInstancesRequest base = initialBuilder.build();
        if (subnets.size() < 2) {
            return claim(new ArrayList<>(ec2.runInstances(base).instances()));
        }

        List<Instance> launched = new ArrayList<>();
        Set<String> spent = new HashSet<>();
        SdkException lastCapacityFailure = null;
        SdkException lastOtherFailure = null;

        while (launched.size() < countToCreate) {
            List<String> usable = subnets.stream()
                    .filter(subnet -> !spent.contains(subnet))
                    .filter(subnet -> !isSubnetInCooldown(subnet))
                    .collect(Collectors.toList());
            if (usable.isEmpty()) {
                /*
                 * Every zone is either spent for this request or cooling down. A cooldown records
                 * what a zone said minutes ago, not what it would say now, so the zones that have
                 * not yet answered this request are asked once regardless rather than the whole
                 * template being passed over on the strength of a stale refusal.
                 */
                usable = subnets.stream()
                        .filter(subnet -> !spent.contains(subnet))
                        .collect(Collectors.toList());
                if (usable.isEmpty()) {
                    break;
                }
                logProvisionInfo(String.format(
                        "Every zone of instance type %s is cooling down; asking them anyway rather than passing the template over",
                        type));
            }

            List<SubnetLaunch> round = shareOutAcrossSubnets(base, countToCreate - launched.size(), usable);
            if (round.isEmpty()) {
                break;
            }
            runTogether(ec2, round);

            for (SubnetLaunch attempt : round) {
                if (attempt.failure != null) {
                    spent.add(attempt.subnetId);
                    String errorCode = attempt.failure instanceof AwsServiceException awsFailure
                                    && awsFailure.awsErrorDetails() != null
                            ? awsFailure.awsErrorDetails().errorCode()
                            : null;
                    if (isInsufficientCapacityError(errorCode)) {
                        markSubnetUnavailable(attempt.subnetId);
                        lastCapacityFailure = attempt.failure;
                        logProvisionInfo(String.format(
                                "Subnet %s has insufficient capacity for instance type %s (%s); its share moves to the zones still answering",
                                attempt.subnetId, type, errorCode));
                    } else {
                        lastOtherFailure = attempt.failure;
                        logProvisionInfo(String.format(
                                "Subnet %s refused its share of %d instance(s): %s",
                                attempt.subnetId, attempt.requested, attempt.failure.getMessage()));
                    }
                    continue;
                }

                launched.addAll(attempt.instances);
                if (attempt.instances.size() < attempt.requested) {
                    /*
                     * A pool that part-filled has given what it has, so it is not worth another
                     * share of this request, but it has not refused either and does not belong in
                     * the cooldown that later requests skip.
                     */
                    spent.add(attempt.subnetId);
                    logProvisionInfo(String.format(
                            "Subnet %s supplied %d of the %d instance(s) it was asked for",
                            attempt.subnetId, attempt.instances.size(), attempt.requested));
                }
            }

            /*
             * No exit on a round that launched nothing. When less is left than there are zones,
             * the shares do not reach every zone, so a round where each zone asked refused still
             * leaves zones that have not been asked at all. Every round either launches something
             * or marks each zone it asked as spent, so the list of zones worth asking strictly
             * shrinks and the loop ends either way.
             */
        }

        if (launched.isEmpty()) {
            if (lastCapacityFailure != null) {
                throw lastCapacityFailure;
            }
            if (lastOtherFailure != null) {
                throw lastOtherFailure;
            }
        }
        if (launched.size() < countToCreate) {
            logProvisionInfo(String.format(
                    "The zones of this template supplied %d of the %d instance(s) asked for",
                    launched.size(), countToCreate));
        }
        return claim(launched);
    }

    /**
     * Marks instances as belonging to this launch until it has attached agents to them.
     *
     * @return the same instances, so this can wrap the value being returned.
     */
    private List<Instance> claim(List<Instance> launched) {
        EC2Cloud cloud = getParent();
        if (cloud != null) {
            cloud.recordLaunched(launched);
        }
        return launched;
    }

    /**
     * Divides what is still wanted evenly between the zones still worth asking and builds a request
     * for each.
     *
     * <p>A share of zero is not requested: when there is less left than there are zones, the
     * remainder is spread one instance per zone over as many as it covers rather than padded out.
     */
    private List<SubnetLaunch> shareOutAcrossSubnets(RunInstancesRequest base, int remaining, List<String> usable) {
        List<SubnetLaunch> round = new ArrayList<>();
        int even = remaining / usable.size();
        int extra = remaining % usable.size();
        for (int i = 0; i < usable.size(); i++) {
            int share = even + (i < extra ? 1 : 0);
            if (share <= 0) {
                continue;
            }
            round.add(new SubnetLaunch(usable.get(i), movedToSubnet(base, usable.get(i), share), share));
        }
        if (!round.isEmpty()) {
            logProvisionInfo(String.format(
                    "Spreading a request for %d instance(s) of type %s across %d zone(s): %s",
                    remaining,
                    type,
                    round.size(),
                    round.stream()
                            .map(attempt -> attempt.subnetId + "=" + attempt.requested)
                            .collect(Collectors.joining(", "))));
        }
        return round;
    }

    /**
     * @return a copy of a request aimed at a different zone.
     *     <p>A copy rather than a freshly built request because building one resolves the key pair
     *     and the security groups from EC2, and neither depends on the zone. Building one per zone
     *     put a dozen uncached describe calls in front of every launch, and did so while holding
     *     this template's monitor, which is long enough for a burst to look like a hang.
     */
    private static RunInstancesRequest movedToSubnet(RunInstancesRequest base, String subnet, int count) {
        RunInstancesRequest.Builder builder = base.toBuilder().maxCount(count);
        List<InstanceNetworkInterfaceSpecification> interfaces = base.networkInterfaces();
        if (interfaces == null || interfaces.isEmpty()) {
            return builder.subnetId(subnet).build();
        }
        List<InstanceNetworkInterfaceSpecification> moved = new ArrayList<>(interfaces);
        moved.set(0, moved.get(0).toBuilder().subnetId(subnet).build());
        return builder.networkInterfaces(moved).build();
    }

    /**
     * Sends a round of requests to EC2 at the same time and waits for all of them.
     *
     * <p>Together rather than one after another because the zones are independent pools and the
     * point of splitting a burst between them is that it costs one round trip instead of one per
     * zone. Run in sequence, a wide request would take as long as the slowest zone multiplied by
     * how many there are, which is the delay this is meant to remove.
     */
    private void runTogether(Ec2Client ec2, List<SubnetLaunch> round) {
        if (round.size() == 1) {
            round.get(0).run(ec2);
            return;
        }
        CompletableFuture.allOf(round.stream()
                        .map(attempt -> CompletableFuture.runAsync(() -> attempt.run(ec2), SUBNET_LAUNCH_EXECUTOR))
                        .toArray(CompletableFuture[]::new))
                .join();
    }

    /** One zone's share of a request, and what came back from it. */
    private static final class SubnetLaunch {

        private final String subnetId;

        private final RunInstancesRequest request;

        private final int requested;

        private List<Instance> instances = Collections.emptyList();

        private SdkException failure;

        SubnetLaunch(String subnetId, RunInstancesRequest request, int requested) {
            this.subnetId = subnetId;
            this.request = request;
            this.requested = requested;
        }

        void run(Ec2Client ec2) {
            try {
                instances = new ArrayList<>(ec2.runInstances(request).instances());
            } catch (SdkException e) {
                failure = e;
            }
        }
    }

    /**
     * Answers a spot launch that no subnet would serve by launching the same instances on-demand,
     * for a template configured to accept that. The request is built afresh so that it carries no
     * spot market options: retrying the refused request unchanged is not a fallback.
     *
     * @throws Ec2Exception the original failure, if this template does not fall back, the failure
     *     was not about capacity, or an on-demand request could not be built.
     */
    private List<Instance> launchOndemandInstead(
            Ec2Client ec2, Image image, int countToCreate, boolean fallbackSpotToOndemand, Ec2Exception spotFailure)
            throws IOException {
        String errorCode = spotFailure.awsErrorDetails() == null
                ? null
                : spotFailure.awsErrorDetails().errorCode();
        RunInstancesRequest.Builder ondemandBuilder = null;
        if (fallbackSpotToOndemand && isInsufficientCapacityError(errorCode)) {
            ondemandBuilder = makeRunInstancesRequest(image, countToCreate, ec2);
        }
        if (ondemandBuilder == null) {
            throw spotFailure;
        }

        logProvisionInfo(
                "No subnet has spot capacity available matching your request, falling back to on-demand instances.");
        return runInstancesWithSubnetFailover(ec2, countToCreate, ondemandBuilder);
    }

    /**
     * @return a request to launch {@code count} instances in the next subnet of the rotation, or
     *     {@code null} if one could not be built.
     */
    @CheckForNull
    private RunInstancesRequest.Builder makeRunInstancesRequest(Image image, int count, Ec2Client ec2)
            throws IOException {
        HashMap<RunInstancesRequest, List<Filter>> requestMap = makeRunInstancesRequestAndFilters(image, count, ec2);
        if (requestMap == null || requestMap.isEmpty()) {
            return null;
        }
        return requestMap.entrySet().iterator().next().getKey().toBuilder().maxCount(count);
    }

    private InstanceMarketOptionsRequest spotMarketOptions() {
        InstanceMarketOptionsRequest.Builder marketOptionsBuilder =
                InstanceMarketOptionsRequest.builder().marketType(MarketType.SPOT);
        if (getSpotBlockReservationDuration() != 0) {
            marketOptionsBuilder.spotOptions(SpotMarketOptions.builder()
                    .blockDurationMinutes(getSpotBlockReservationDuration() * 60)
                    .build());
        }
        return marketOptionsBuilder.build();
    }

    void wakeOrphansOrStoppedUp(Ec2Client ec2, List<Instance> orphansOrStopped) {
        List<String> instances = new ArrayList<>();
        for (Instance instance : orphansOrStopped) {
            if (instance.state().name().equals(InstanceStateName.STOPPING)
                    || instance.state().name().equals(InstanceStateName.STOPPED)) {
                logProvisionInfo("Found stopped instances - will start it: " + instance);
                instances.add(instance.instanceId());
            } else {
                // Should be pending or running at this point, just let it come up
                logProvisionInfo(
                        "Found existing pending or running: " + instance.state().name() + " instance: " + instance);
            }
        }

        if (!instances.isEmpty()) {
            StartInstancesRequest siRequest =
                    StartInstancesRequest.builder().instanceIds(instances).build();
            StartInstancesResponse siResult = ec2.startInstances(siRequest);
            logProvisionInfo("Result of starting stopped instances:" + siResult);
        }
    }

    List<EC2AbstractSlave> toSlaves(List<Instance> newInstances) throws IOException {
        try {
            List<EC2AbstractSlave> slaves = new ArrayList<>(newInstances.size());
            for (Instance instance : newInstances) {
                EC2AbstractSlave slave = newOndemandSlave(instance);
                // The agent type says nothing about the lifecycle here, so take it off the description
                slave.noteLifecycle(instance);
                slaves.add(slave);
                logProvisionInfo("Return instance: " + instance);
            }
            return slaves;
        } catch (FormException e) {
            throw new AssertionError(e); // we should have discovered all
            // configuration issues upfront
        }
    }

    /**
     * Broadens the subnet of the launch filters to every subnet this template may launch into.
     *
     * <p>The filters describe the launch that is about to happen, which goes to the one subnet the
     * rotation picked. An instance this template left behind in any of its other subnets is still
     * one it could adopt, and is still costing money until something claims or terminates it.
     * Searching only the subnet in hand leaves the rest to be found by coincidence, which on a
     * template spanning an availability zone per subnet means mostly not at all.
     *
     * @return the filters unchanged when the template has at most one subnet, since there is then
     *     nothing to broaden.
     */
    private List<Filter> subnetFilterWidenedToTemplate(List<Filter> diFilters) {
        List<String> subnets = getAllSubnetIds();
        if (subnets.size() <= 1) {
            return diFilters;
        }
        List<Filter> widened = new ArrayList<>(diFilters.size());
        for (Filter filter : diFilters) {
            if ("subnet-id".equals(filter.name())) {
                widened.add(Filter.builder().name("subnet-id").values(subnets).build());
            } else {
                widened.add(filter);
            }
        }
        return widened;
    }

    /**
     * @return whether no agent has ever run on this instance, which makes it capacity that was
     *     launched and never claimed rather than an instance that has been used.
     * @see EC2Tag#TAG_NAME_JENKINS_AGENT_CONNECTED
     */
    static boolean hasNeverCarriedAnAgent(@NonNull Instance instance) {
        return EC2OrphanedInstanceInventory.tagValue(instance, EC2Tag.TAG_NAME_JENKINS_AGENT_CONNECTED) == null
                && EC2OrphanedInstanceInventory.tagValue(instance, EC2Tag.TAG_NAME_JENKINS_AGENT_ATTEMPTED) == null;
    }

    List<Instance> findOrphansOrStopped(DescribeInstancesResponse diResult, int number) {
        List<Instance> orphansOrStopped = new ArrayList<>();
        int count = 0;
        for (Reservation reservation : diResult.reservations()) {
            for (Instance instance : reservation.instances()) {
                if (!isSameIamInstanceProfile(instance)) {
                    logInstanceCheck(
                            instance,
                            ". false - IAM Instance profile does not match: " + instance.iamInstanceProfile());
                    continue;
                }

                if (isTerminatingOrShuttindDown(instance.state().name())) {
                    logInstanceCheck(instance, ". false - Instance is terminated or shutting down");
                    continue;
                }

                if (checkInstance(instance)) {
                    logProvisionInfo("Found existing instance: " + instance);
                    orphansOrStopped.add(instance);
                    count++;
                }

                if (count == number) {
                    return orphansOrStopped;
                }
            }
        }
        return orphansOrStopped;
    }

    private void setupRootDevice(Image image, List<BlockDeviceMapping> deviceMappings) {
        if (!DeviceType.EBS.equals(image.rootDeviceType())) {
            return;
        }

        // get the root device (only one expected in the blockmappings)
        if (deviceMappings.isEmpty()) {
            LOGGER.warning("AMI missing block devices");
            return;
        }
        BlockDeviceMapping rootMapping = deviceMappings.get(0);
        LOGGER.info("AMI had " + rootMapping.deviceName());
        LOGGER.info(rootMapping.ebs().toString());

        // Create a new AMI mapping as a copy of the existing one
        BlockDeviceMapping.Builder newRootMappingBuilder = rootMapping.toBuilder();
        EbsBlockDevice.Builder newRootDeviceBuilder = rootMapping.ebs().toBuilder();

        if (deleteRootOnTermination) {
            newRootDeviceBuilder.deleteOnTermination(Boolean.TRUE);
            // Check if the root device is already in the mapping and update it
            for (final BlockDeviceMapping mapping : image.blockDeviceMappings()) {
                LOGGER.info("Request had " + mapping.deviceName());
                if (rootMapping.deviceName().equals(mapping.deviceName())) {
                    // Existing mapping found, replace with the copy
                    newRootMappingBuilder.ebs(newRootDeviceBuilder.build());
                    deviceMappings.remove(0);
                    deviceMappings.add(0, newRootMappingBuilder.build());
                }
            }
        }

        // New existing mapping found, add a new one as the root
        newRootDeviceBuilder.encrypted(ebsEncryptRootVolume.getValue());
        String message = String.format(
                "EBS default encryption value set to: %s (%s)",
                ebsEncryptRootVolume.getDisplayText(), ebsEncryptRootVolume.getValue());
        logProvisionInfo(message);
        newRootMappingBuilder.ebs(newRootDeviceBuilder.build());
        deviceMappings.add(0, newRootMappingBuilder.build());
    }

    private List<BlockDeviceMapping> getNewEphemeralDeviceMapping(Image image) {

        final List<BlockDeviceMapping> oldDeviceMapping = image.blockDeviceMappings();

        final Set<String> occupiedDevices = new HashSet<>();
        for (final BlockDeviceMapping mapping : oldDeviceMapping) {

            occupiedDevices.add(mapping.deviceName());
        }

        final List<String> available =
                new ArrayList<>(Arrays.asList("ephemeral0", "ephemeral1", "ephemeral2", "ephemeral3"));

        final List<BlockDeviceMapping> newDeviceMapping = new ArrayList<>(4);
        for (char suffix = 'b'; suffix <= 'z' && !available.isEmpty(); suffix++) {

            final String deviceName = String.format("/dev/xvd%s", suffix);

            if (occupiedDevices.contains(deviceName)) {
                continue;
            }

            final BlockDeviceMapping newMapping = BlockDeviceMapping.builder()
                    .deviceName(deviceName)
                    .virtualName(available.get(0))
                    .build();

            newDeviceMapping.add(newMapping);
            available.remove(0);
        }

        return newDeviceMapping;
    }

    private void setupEphemeralDeviceMapping(Image image, List<BlockDeviceMapping> deviceMappings) {
        // Don't wipe out pre-existing mappings
        deviceMappings.addAll(getNewEphemeralDeviceMapping(image));
    }

    @NonNull
    private static List<String> makeImageAttributeList(@CheckForNull String attr) {
        return Stream.of(Util.tokenize(Util.fixNull(attr))).collect(Collectors.toList());
    }

    @NonNull
    private DescribeImagesRequest makeDescribeImagesRequest() throws SdkException {
        List<String> imageIds =
                Util.fixEmptyAndTrim(ami) == null ? Collections.emptyList() : Collections.singletonList(ami);
        List<String> owners = makeImageAttributeList(amiOwners);
        List<String> users = makeImageAttributeList(amiUsers);
        List<Filter> filters = EC2Filter.toFilterList(amiFilters);

        // Raise an exception if there were no search attributes.
        // This is legal but not what anyone wants - it will
        // launch random recently created public AMIs.
        int numAttrs =
                Stream.of(imageIds, owners, users, filters).mapToInt(List::size).sum();
        if (numAttrs == 0) {
            throw SdkException.builder()
                    .message("Neither AMI ID nor AMI search attributes provided")
                    .build();
        }

        return DescribeImagesRequest.builder()
                .imageIds(imageIds)
                .owners(owners)
                .executableUsers(users)
                .filters(filters)
                .build();
    }

    @NonNull
    private Image getImage() throws SdkException {
        Image cached = getImageCache().get();
        if (cached != null) {
            return cached;
        }

        DescribeImagesRequest request = makeDescribeImagesRequest();

        LOGGER.info("Getting image for request " + request);
        List<Image> images =
                new ArrayList<>(getParent().connect().describeImages(request).images());
        if (images.isEmpty()) {
            throw SdkException.builder()
                    .message("Unable to find image for request " + request)
                    .build();
        }

        // Sort in reverse by creation date to get latest image
        images.sort(Comparator.comparing(Image::creationDate).reversed());
        return getImageCache().put(images.get(0));
    }

    private void setupCustomDeviceMapping(List<BlockDeviceMapping> deviceMappings) {
        if (customDeviceMapping != null && !customDeviceMapping.isBlank()) {
            deviceMappings.addAll(DeviceMappingParser.parse(customDeviceMapping));
        }
    }

    /**
     * Provision new agents for EC2 spot instances to call back to Jenkins
     */
    private List<EC2AbstractSlave> provisionSpot(Image image, int number, EnumSet<ProvisionOptions> provisionOptions)
            throws IOException {
        if (!spotConfig.useBidPrice) {
            /*
             * Bidding the on-demand price launches through RunInstances with spot market options,
             * which takes a count like any other launch. Asking for one at a time would serve a
             * request for twenty agents one instance per provisioning pass, so a label whose
             * cheapest hardware is spot would meet a burst on its more expensive templates.
             */
            return provisionOndemand(image, number, provisionOptions, true, spotConfig.getFallbackToOndemand());
        }

        Ec2Client ec2 = getParent().connect();
        String imageId = image.imageId();

        try {
            LOGGER.info("Launching " + imageId + " for template " + description);

            KeyPair keyPair = getKeyPair(ec2);

            RequestSpotInstancesRequest.Builder spotRequestBuilder = RequestSpotInstancesRequest.builder();

            // Validate spot bid before making the request
            if (getSpotMaxBidPrice() == null) {
                throw SdkException.builder()
                        .message("Invalid Spot price specified: " + getSpotMaxBidPrice())
                        .build();
            }

            spotRequestBuilder.spotPrice(getSpotMaxBidPrice());
            spotRequestBuilder.instanceCount(number);

            RequestSpotLaunchSpecification.Builder launchSpecificationBuilder =
                    RequestSpotLaunchSpecification.builder();

            launchSpecificationBuilder.imageId(imageId);
            launchSpecificationBuilder.instanceType(type);
            launchSpecificationBuilder.ebsOptimized(ebsOptimized);
            launchSpecificationBuilder.monitoring(
                    RunInstancesMonitoringEnabled.builder().enabled(monitoring).build());

            String zone = getZone();
            if (zone != null && !zone.isBlank()) {
                SpotPlacement placement =
                        SpotPlacement.builder().availabilityZone(zone).build();
                launchSpecificationBuilder.placement(placement);
            }

            InstanceNetworkInterfaceSpecification.Builder netBuilder = InstanceNetworkInterfaceSpecification.builder();
            String subnetId = chooseSubnetId();
            LOGGER.log(Level.FINE, () -> String.format("Chose subnetId %s", subnetId));
            if (subnetId != null && !subnetId.isBlank()) {
                netBuilder.subnetId(subnetId);

                /*
                 * If we have a subnet ID then we can only use VPC security groups
                 */
                if (!securityGroupSet.isEmpty()) {
                    List<String> groupIds = getEc2SecurityGroups(ec2);
                    if (!groupIds.isEmpty()) {
                        netBuilder.groups(groupIds);
                    }
                }
            } else {
                if (!securityGroupSet.isEmpty()) {
                    List<String> groupIds =
                            getSecurityGroupsBy("group-name", securityGroupSet, ec2).securityGroups().stream()
                                    .map(SecurityGroup::groupId)
                                    .collect(Collectors.toList());
                    netBuilder.groups(groupIds);
                }
            }

            String userDataString = Base64.getEncoder().encodeToString(userData.getBytes(StandardCharsets.UTF_8));

            launchSpecificationBuilder.userData(userDataString);
            launchSpecificationBuilder.keyName(keyPair.getKeyPairInfo().keyName());
            launchSpecificationBuilder.instanceType(type);

            switch (getAssociateIPStrategy()) {
                case PUBLIC_IP:
                    netBuilder.associatePublicIpAddress(true);
                    break;
                case PRIVATE_IP:
                case DEFAULT:
                    netBuilder.associatePublicIpAddress(false);
                    break;
                case SUBNET:
                    break;
            }

            netBuilder.deviceIndex(0);
            launchSpecificationBuilder.networkInterfaces(netBuilder.build());

            HashSet<Tag> instTags = buildTags(EC2Cloud.EC2_SLAVE_TYPE_SPOT);

            String iamProfile = getIamInstanceProfile();
            if (iamProfile != null && !iamProfile.isBlank()) {
                launchSpecificationBuilder.iamInstanceProfile(IamInstanceProfileSpecification.builder()
                        .arn(iamProfile)
                        .build());
            }

            launchSpecificationBuilder.blockDeviceMappings(getBlockDeviceMappings(image));

            spotRequestBuilder.launchSpecification(launchSpecificationBuilder.build());

            if (getSpotBlockReservationDuration() != 0) {
                spotRequestBuilder.blockDurationMinutes(getSpotBlockReservationDuration() * 60);
            }

            List<TagSpecification> tagList = new ArrayList<>();
            tagList.add(TagSpecification.builder()
                    .tags(instTags)
                    .resourceType(ResourceType.SPOT_INSTANCES_REQUEST)
                    .build());
            spotRequestBuilder.tagSpecifications(tagList);

            RequestSpotInstancesResponse reqResult;
            try {
                // Make the request for a new Spot instance
                reqResult = ec2.requestSpotInstances(spotRequestBuilder.build());
            } catch (Ec2Exception e) {
                if (spotConfig.getFallbackToOndemand()
                        && "MaxSpotInstanceCountExceeded"
                                .equals(e.awsErrorDetails().errorCode())) {
                    logProvisionInfo(
                            "There is no spot capacity available matching your request, falling back to on-demand instance.");
                    return provisionOndemand(image, number, provisionOptions);
                } else {
                    throw e;
                }
            }

            List<SpotInstanceRequest> reqInstances = reqResult.spotInstanceRequests();
            if (reqInstances.isEmpty()) {
                throw SdkException.builder().message("No spot instances found").build();
            }

            List<EC2AbstractSlave> slaves = new ArrayList<>(reqInstances.size());
            for (SpotInstanceRequest spotInstReq : reqInstances) {
                if (spotInstReq == null) {
                    throw SdkException.builder()
                            .message("Spot instance request is null")
                            .build();
                }
                String slaveName = spotInstReq.spotInstanceRequestId();

                if (spotConfig.getFallbackToOndemand()) {
                    for (int i = 0; i < 2 && spotInstReq.status().code().equals("pending-evaluation"); i++) {
                        LOGGER.info("Spot request " + slaveName + " is still pending evaluation");
                        Thread.sleep(5000);
                        LOGGER.info("Fetching info about spot request " + slaveName);
                        DescribeSpotInstanceRequestsRequest describeRequest =
                                DescribeSpotInstanceRequestsRequest.builder()
                                        .spotInstanceRequestIds(slaveName)
                                        .build();
                        spotInstReq = ec2.describeSpotInstanceRequests(describeRequest)
                                .spotInstanceRequests()
                                .get(0);
                    }

                    List<String> spotRequestBadCodes =
                            Arrays.asList("capacity-not-available", "capacity-oversubscribed", "price-too-low");
                    if (spotRequestBadCodes.contains(spotInstReq.status().code())) {
                        LOGGER.info(
                                "There is no spot capacity available matching your request, falling back to on-demand instance.");
                        List<String> requestsToCancel = reqInstances.stream()
                                .map(SpotInstanceRequest::spotInstanceRequestId)
                                .collect(Collectors.toList());
                        CancelSpotInstanceRequestsRequest cancelRequest = CancelSpotInstanceRequestsRequest.builder()
                                .spotInstanceRequestIds(requestsToCancel)
                                .build();
                        ec2.cancelSpotInstanceRequests(cancelRequest);
                        return provisionOndemand(image, number, provisionOptions);
                    }
                }

                // Now that we have our Spot request, we can set tags on it
                updateRemoteTags(
                        ec2, instTags, "InvalidSpotInstanceRequestID.NotFound", spotInstReq.spotInstanceRequestId());

                // That was a remote request - we should also update our local instance data
                SpotInstanceRequest.Builder spotInstReqBuilder = spotInstReq.toBuilder();
                spotInstReqBuilder.tags(instTags);

                // If the spot request is already fulfilled with an instance ID, tag the instance immediately
                if (spotInstReq.instanceId() != null
                        && !spotInstReq.instanceId().isBlank()) {
                    tagSpotInstance(ec2, spotInstReq.instanceId(), instTags);
                }

                LOGGER.info("Spot instance id in provision: " + spotInstReq.spotInstanceRequestId());

                slaves.add(newSpotSlave(spotInstReqBuilder.build()));
            }

            return slaves;

        } catch (FormException e) {
            throw new AssertionError(); // we should have discovered all
            // configuration issues upfront
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(e);
        }
    }

    private List<BlockDeviceMapping> getBlockDeviceMappings(Image image) {
        List<BlockDeviceMapping> newMappings = new ArrayList<>(image.blockDeviceMappings());

        setupRootDevice(image, newMappings);

        if (useEphemeralDevices) {
            newMappings.addAll(getNewEphemeralDeviceMapping(image));
        } else {
            if (customDeviceMapping != null && !customDeviceMapping.isBlank()) {
                newMappings.addAll(DeviceMappingParser.parse(customDeviceMapping));
            }
        }
        return newMappings;
    }

    private HashSet<Tag> buildTags(String slaveType) {
        boolean hasCustomTypeTag = false;
        boolean hasJenkinsServerUrlTag = false;
        HashSet<Tag> instTags = new HashSet<>();
        if (tags != null && !tags.isEmpty()) {
            for (EC2Tag t : tags) {
                instTags.add(Tag.builder().key(t.getName()).value(t.getValue()).build());
                if (Objects.equals(t.getName(), EC2Tag.TAG_NAME_JENKINS_SLAVE_TYPE)) {
                    hasCustomTypeTag = true;
                }
                if (Objects.equals(t.getName(), EC2Tag.TAG_NAME_JENKINS_SERVER_URL)) {
                    hasJenkinsServerUrlTag = true;
                }
            }
        }
        if (!hasCustomTypeTag) {
            instTags.add(Tag.builder()
                    .key(EC2Tag.TAG_NAME_JENKINS_SLAVE_TYPE)
                    .value(EC2Cloud.getSlaveTypeTagValue(slaveType, description))
                    .build());
        }
        JenkinsLocationConfiguration jenkinsLocation = JenkinsLocationConfiguration.get();
        if (!hasJenkinsServerUrlTag && jenkinsLocation.getUrl() != null) {
            instTags.add(Tag.builder()
                    .key(EC2Tag.TAG_NAME_JENKINS_SERVER_URL)
                    .value(jenkinsLocation.getUrl())
                    .build());
        }

        if (parent != null && parent.name != null && !parent.name.isBlank()) {
            instTags.add(Tag.builder()
                    .key(EC2Tag.TAG_NAME_JENKINS_CLOUD_NAME)
                    .value(parent.name)
                    .build());
        }

        return instTags;
    }

    protected EC2OndemandSlave newOndemandSlave(Instance inst) throws FormException, IOException {
        EC2AgentConfig.OnDemand config = new EC2AgentConfig.OnDemandBuilder()
                .withName(getSlaveName(inst.instanceId()))
                .withInstanceId(inst.instanceId())
                .withDescription(description)
                .withRemoteFS(remoteFS)
                .withNumExecutors(getNumExecutors())
                .withLabelString(labels)
                .withMode(mode)
                .withInitScript(initScript)
                .withTmpDir(tmpDir)
                .withNodeProperties(nodeProperties.toList())
                .withRemoteAdmin(remoteAdmin)
                .withJavaPath(javaPath)
                .withJvmopts(jvmopts)
                .withStopOnTerminate(stopOnTerminate)
                .withIdleTerminationMinutes(idleTerminationMinutes)
                .withPublicDNS(inst.publicDnsName())
                .withPrivateDNS(inst.privateDnsName())
                .withTags(EC2Tag.fromAmazonTags(inst.tags()))
                .withCloudName(parent.name)
                .withLaunchTimeout(getLaunchTimeout())
                .withAmiType(amiType)
                .withConnectionStrategy(connectionStrategy)
                .withMaxTotalUses(maxTotalUses)
                .withTenancyAttribute(tenancy)
                .withMetadataSupported(metadataSupported)
                .withMetadataEndpointEnabled(metadataEndpointEnabled)
                .withMetadataTokensRequired(metadataTokensRequired)
                .withMetadataHopsLimit(metadataHopsLimit)
                .build();
        return EC2AgentFactory.getInstance().createOnDemandAgent(config);
    }

    protected EC2SpotSlave newSpotSlave(SpotInstanceRequest sir) throws FormException, IOException {
        EC2AgentConfig.Spot config = new EC2AgentConfig.SpotBuilder()
                .withName(getSlaveName(sir.spotInstanceRequestId()))
                .withSpotInstanceRequestId(sir.spotInstanceRequestId())
                .withDescription(description)
                .withRemoteFS(remoteFS)
                .withNumExecutors(getNumExecutors())
                .withMode(mode)
                .withInitScript(initScript)
                .withTmpDir(tmpDir)
                .withLabelString(labels)
                .withNodeProperties(nodeProperties.toList())
                .withRemoteAdmin(remoteAdmin)
                .withJavaPath(javaPath)
                .withJvmopts(jvmopts)
                .withIdleTerminationMinutes(idleTerminationMinutes)
                .withTags(EC2Tag.fromAmazonTags(sir.tags()))
                .withCloudName(parent.name)
                .withLaunchTimeout(getLaunchTimeout())
                .withAmiType(amiType)
                .withConnectionStrategy(connectionStrategy)
                .withMaxTotalUses(maxTotalUses)
                .build();
        return EC2AgentFactory.getInstance().createSpotAgent(config);
    }

    /**
     * Get a KeyPair from the configured information for the agent template
     */
    @CheckForNull
    private KeyPair getKeyPair(Ec2Client ec2) throws IOException, SdkException {
        KeyPair keyPair = getParent().resolveKeyPair(ec2);
        if (keyPair == null) {
            throw SdkException.builder()
                    .message("No matching keypair found on EC2. Is the EC2 private key a valid one?")
                    .build();
        }
        LOGGER.fine("found matching keypair");
        return keyPair;
    }

    /**
     * Update the tags stored in EC2 with the specified information. Re-try 5 times if instances isn't up by
     * catchErrorCode - e.g. InvalidSpotInstanceRequestID.NotFound or InvalidInstanceRequestID.NotFound
     *
     * @param ec2
     * @param instTags
     * @param catchErrorCode
     * @param params
     * @throws InterruptedException
     */
    private void updateRemoteTags(
            Ec2Client ec2, Collection<Tag> instTags, @NonNull String catchErrorCode, String... params)
            throws InterruptedException {
        for (int i = 0; i < 5; i++) {
            try {
                ec2.createTags(CreateTagsRequest.builder()
                        .resources(params)
                        .tags(instTags)
                        .build());
                break;
            } catch (AwsServiceException e) {
                if (catchErrorCode.equals(e.awsErrorDetails().errorCode())) {
                    Thread.sleep(5000);
                    continue;
                }
                LOGGER.log(Level.SEVERE, e.awsErrorDetails().errorMessage(), e);
            }
        }
    }

    /**
     * Tag a spot instance and its volumes immediately when the instance ID becomes available.
     * This ensures tags are applied at instance creation time rather than waiting for connection.
     *
     * @param ec2
     * @param instanceId
     * @param instTags
     */
    private void tagSpotInstance(Ec2Client ec2, String instanceId, Collection<Tag> instTags) {
        try {
            LOGGER.info("Tagging spot instance " + instanceId + " at creation time");
            List<String> resources = new ArrayList<>();
            resources.add(instanceId);

            ec2.createTags(CreateTagsRequest.builder()
                    .resources(resources)
                    .tags(instTags)
                    .build());
        } catch (AwsServiceException e) {
            LOGGER.log(
                    Level.WARNING,
                    "Failed to tag spot instance " + instanceId + " at creation: "
                            + e.awsErrorDetails().errorMessage(),
                    e);
        }
    }

    /**
     * As {@link #getEc2SecurityGroups}, reusing the answer given for the same subnet recently. The
     * groups a template launches with are configuration, so resolving them again per launch only
     * puts another describe in front of it.
     */
    private List<String> getCachedEc2SecurityGroups(Ec2Client ec2) throws SdkException {
        ExpiringValue<List<String>> cache = securityGroupIdsFor(getCurrentSubnetId());
        List<String> cached = cache.get();
        return cached != null ? cached : cache.put(getEc2SecurityGroups(ec2));
    }

    /**
     * As above for a template that names no subnet, where the group names are resolved to ids
     * directly rather than against a VPC.
     */
    private List<String> getCachedSecurityGroupIdsByName(Ec2Client ec2) throws SdkException {
        ExpiringValue<List<String>> cache = securityGroupIdsFor(null);
        List<String> cached = cache.get();
        if (cached != null) {
            return cached;
        }
        return cache.put(getSecurityGroupsBy("group-name", securityGroupSet, ec2).securityGroups().stream()
                .map(SecurityGroup::groupId)
                .collect(Collectors.toList()));
    }

    /**
     * Get a list of security group ids for the agent
     */
    private List<String> getEc2SecurityGroups(Ec2Client ec2) throws SdkException {
        LOGGER.log(
                Level.FINE,
                () -> String.format(
                        "Get security group %s for EC2Cloud %s with currentSubnetId %s",
                        securityGroupSet, this.getParent().name, getCurrentSubnetId()));
        List<String> groupIds = new ArrayList<>();
        DescribeSecurityGroupsResponse groupResult = getSecurityGroupsBy("group-name", securityGroupSet, ec2);
        if (groupResult.securityGroups().isEmpty()) {
            groupResult = getSecurityGroupsBy("group-id", securityGroupSet, ec2);
        }

        for (SecurityGroup group : groupResult.securityGroups()) {
            LOGGER.log(
                    Level.FINE,
                    () -> String.format(
                            "Checking security group %s (vpc-id = %s, subnet-id = %s)",
                            group.groupId(), group.vpcId(), getCurrentSubnetId()));
            if (group.vpcId() != null && !group.vpcId().isEmpty()) {
                List<Filter> filters = new ArrayList<>();
                filters.add(
                        Filter.builder().name("vpc-id").values(group.vpcId()).build());
                filters.add(Filter.builder().name("state").values("available").build());
                filters.add(Filter.builder()
                        .name("subnet-id")
                        .values(getCurrentSubnetId())
                        .build());

                DescribeSubnetsResponse subnetResult = ec2.describeSubnets(
                        DescribeSubnetsRequest.builder().filters(filters).build());

                List<Subnet> subnets = subnetResult.subnets();
                if (subnets != null && !subnets.isEmpty()) {
                    LOGGER.log(Level.FINE, () -> "Adding security group");
                    groupIds.add(group.groupId());
                }
            }
        }

        if (securityGroupSet.size() != groupIds.size()) {
            throw SdkException.builder()
                    .message("Security groups must all be VPC security groups to work in a VPC context")
                    .build();
        }

        return groupIds;
    }

    private DescribeSecurityGroupsResponse getSecurityGroupsBy(
            String filterName, Set<String> filterValues, Ec2Client ec2) {
        DescribeSecurityGroupsRequest groupReq = DescribeSecurityGroupsRequest.builder()
                .filters(Filter.builder().name(filterName).values(filterValues).build())
                .build();
        return ec2.describeSecurityGroups(groupReq);
    }

    /**
     * Provisions a new EC2 agent based on the currently running instance on EC2, instead of starting a new one.
     */
    public EC2AbstractSlave attach(String instanceId, TaskListener listener) throws SdkException, IOException {
        PrintStream logger = listener.getLogger();
        Ec2Client ec2 = getParent().connect();

        try {
            logger.println("Attaching to " + instanceId);
            LOGGER.info("Attaching to " + instanceId);
            DescribeInstancesRequest request = DescribeInstancesRequest.builder()
                    .instanceIds(Collections.singletonList(instanceId))
                    .build();
            Instance inst = ec2.describeInstances(request)
                    .reservations()
                    .get(0)
                    .instances()
                    .get(0);
            return newOndemandSlave(inst);
        } catch (FormException e) {
            throw new AssertionError(); // we should have discovered all
            // configuration issues upfront
        }
    }

    /**
     * Initializes data structure that we don't persist.
     */
    protected Object readResolve() {
        Jenkins j = Jenkins.getInstanceOrNull();
        if (j != null) {
            j.checkPermission(Jenkins.ADMINISTER);
        }

        securityGroupSet = parseSecurityGroups();

        /**
         * In releases of this plugin prior to 1.18, template-specific instance caps could be configured but were not
         * enforced. As a result, it was possible to have the instance cap for a template be configured to 0 (zero) with
         * no ill effects. Starting with version 1.18, template-specific instance caps are enforced, so if a
         * configuration has a cap of zero for a template, no instances will be launched from that template. Since there
         * is no practical value of intentionally setting the cap to zero, this block will override such a setting to a
         * value that means 'no cap'.
         */
        if (instanceCap == 0) {
            instanceCap = Integer.MAX_VALUE;
        }

        if (amiType == null) {
            amiType = new UnixData(rootCommandPrefix, slaveCommandPrefix, slaveCommandSuffix, sshPort, null);
        }

        if (type != null && !type.isEmpty()) {
            type = InstanceTypeCompat.of(type).toString();
        }

        if (associateIPStrategy == null) {
            associateIPStrategy = AssociateIPStrategy.backwardsCompatible(associatePublicIp);
        }

        // 1.43 new parameters
        if (connectionStrategy == null) {
            connectionStrategy = ConnectionStrategy.backwardsCompatible(
                    usePrivateDnsName, connectUsingPublicIp, AssociateIPStrategy.PUBLIC_IP == associateIPStrategy);
        }

        if (maxTotalUses == 0) {
            maxTotalUses = -1;
        }

        if (nodeProperties == null) {
            nodeProperties = new DescribableList<>(Saveable.NOOP);
        }

        if (tenancy == null) {
            tenancy = Tenancy.Default;
        }

        // migration of old value to new variable.
        if (useDedicatedTenancy) {
            tenancy = Tenancy.Dedicated;
        }

        if (ebsEncryptRootVolume == null) {
            ebsEncryptRootVolume = EbsEncryptRootVolume.DEFAULT;
        }

        if (metadataSupported == null) {
            metadataSupported = EC2AbstractSlave.DEFAULT_METADATA_ENDPOINT_ENABLED;
        }
        if (metadataEndpointEnabled == null) {
            metadataEndpointEnabled = EC2AbstractSlave.DEFAULT_METADATA_ENDPOINT_ENABLED;
        }
        if (metadataTokensRequired == null) {
            metadataTokensRequired = EC2AbstractSlave.DEFAULT_METADATA_TOKENS_REQUIRED;
        }
        if (metadataHopsLimit == null) {
            metadataHopsLimit = EC2AbstractSlave.DEFAULT_METADATA_HOPS_LIMIT;
        }
        if (javaPath == null || javaPath.isBlank()) {
            javaPath = EC2AbstractSlave.DEFAULT_JAVA_PATH;
        }
        if (enclaveEnabled == null) {
            enclaveEnabled = EC2AbstractSlave.DEFAULT_ENCLAVE_ENABLED;
        }

        return this;
    }

    @Override
    public Descriptor<SlaveTemplate> getDescriptor() {
        return Jenkins.get().getDescriptor(getClass());
    }

    public int getLaunchTimeout() {
        return launchTimeout <= 0 ? Integer.MAX_VALUE : launchTimeout;
    }

    public String getLaunchTimeoutStr() {
        if (launchTimeout == Integer.MAX_VALUE) {
            return "";
        } else {
            return String.valueOf(launchTimeout);
        }
    }

    public boolean isWindowsSlave() {
        return amiType.isWindows();
    }

    public boolean isUnixSlave() {
        return amiType.isUnix();
    }

    public boolean isMacAgent() {
        return amiType.isMac();
    }

    public boolean isSSHAgent() {
        return amiType.isSSHAgent();
    }

    public boolean isWinRMAgent() {
        return amiType.isWinRMAgent();
    }

    public Secret getAdminPassword() {
        return amiType.isWinRMAgent() ? ((WindowsData) amiType).getPassword() : Secret.fromString("");
    }

    public boolean isUseHTTPS() {
        return amiType.isWinRMAgent() && ((WindowsData) amiType).isUseHTTPS();
    }

    /**
     *
     * @param ec2
     * @param allSubnets if true, uses all subnets defined for this SlaveTemplate as the filter, else will only use the current subnet
     * @return DescribeInstancesResult of DescribeInstanceRequst constructed from this SlaveTemplate's configs
     */
    DescribeInstancesResponse getDescribeInstanceResult(Ec2Client ec2, boolean allSubnets) throws IOException {
        HashMap<RunInstancesRequest, List<Filter>> runInstancesRequestFilterMap =
                makeRunInstancesRequestAndFilters(getImage(), 1, ec2, false);
        Map.Entry<RunInstancesRequest, List<Filter>> entry =
                runInstancesRequestFilterMap.entrySet().iterator().next();
        List<Filter> diFilters = entry.getValue();

        if (allSubnets) {
            /* remove any existing subnet-id filters */
            List<Filter> rmvFilters = new ArrayList<>();
            for (Filter f : diFilters) {
                if (f.name().equals("subnet-id")) {
                    rmvFilters.add(f);
                }
            }
            for (Filter f : rmvFilters) {
                diFilters.remove(f);
            }

            /* Add filter using all subnets defined for this SlaveTemplate */
            Filter subnetFilter = Filter.builder()
                    .name("subnet-id")
                    .values(Arrays.asList(getSubnetId().split(EC2_RESOURCE_ID_DELIMETERS)))
                    .build();
            diFilters.add(subnetFilter);
        }

        DescribeInstancesRequest diRequest =
                DescribeInstancesRequest.builder().filters(diFilters).build();
        return ec2.describeInstances(diRequest);
    }

    public boolean isAllowSelfSignedCertificate() {
        return amiType.isWinRMAgent() && ((WindowsData) amiType).isAllowSelfSignedCertificate();
    }

    @Extension
    public static final class OnSaveListener extends SaveableListener {
        @Override
        public void onChange(Saveable o, XmlFile file) {
            if (o instanceof Jenkins) {
                MinimumInstanceChecker.checkForMinimumInstances();
            }
        }
    }

    @Extension
    public static final class DescriptorImpl extends Descriptor<SlaveTemplate> {

        @Override
        public String getDisplayName() {
            return "";
        }

        public List<Descriptor<AMITypeData>> getAMITypeDescriptors() {
            return Jenkins.get().getDescriptorList(AMITypeData.class);
        }

        /**
         * Since this shares much of the configuration with {@link EC2Computer}, check its help page, too.
         */
        @Override
        public String getHelpFile(String fieldName) {
            String p = super.getHelpFile(fieldName);
            if (p != null) {
                return p;
            }
            Descriptor slaveDescriptor = Jenkins.get().getDescriptor(EC2OndemandSlave.class);
            if (slaveDescriptor != null) {
                p = slaveDescriptor.getHelpFile(fieldName);
                if (p != null) {
                    return p;
                }
            }
            slaveDescriptor = Jenkins.get().getDescriptor(EC2SpotSlave.class);
            if (slaveDescriptor != null) {
                return slaveDescriptor.getHelpFile(fieldName);
            }
            return null;
        }

        /**
         * Checks a template's name on its page or on the page of a new template, which send the name of the cloud,
         * and the template's name before it is renamed.
         */
        @Restricted(NoExternalUse.class)
        @POST
        public FormValidation doCheckName(
                @QueryParameter String value, @QueryParameter String cloudName, @QueryParameter String originalName) {
            if (!Jenkins.get().hasPermission(Jenkins.ADMINISTER)) {
                return FormValidation.ok();
            }
            try {
                Cloud cloud = Jenkins.get().getCloud(Util.fixNull(cloudName));
                if (cloud instanceof EC2Cloud ec2Cloud) {
                    ec2Cloud.checkTemplateName(value, ec2Cloud.getTemplateByName(originalName));
                } else {
                    Jenkins.checkGoodName(Util.fixNull(value).trim());
                }
                return FormValidation.ok();
            } catch (Failure e) {
                return FormValidation.error(e.getMessage());
            }
        }

        @Restricted(NoExternalUse.class)
        @POST
        public FormValidation doCheckDescription(@QueryParameter String value) {
            try {
                Jenkins.checkGoodName(value);
                return FormValidation.ok();
            } catch (Failure e) {
                return FormValidation.error(e.getMessage());
            }
        }

        @RequirePOST
        @SuppressWarnings("lgtm[jenkins/no-permission-check]")
        public FormValidation doValidateType(@QueryParameter String value) {
            InstanceType instanceType = InstanceType.fromValue(value);

            if (instanceType == InstanceType.UNKNOWN_TO_SDK_VERSION) {
                return FormValidation.error("Instance type unknown to SDK version");
            }

            return FormValidation.ok();
        }

        /***
         * Check that the AMI requested is available in the cloud and can be used.
         */
        @RequirePOST
        public FormValidation doValidateAmi(
                @QueryParameter boolean useInstanceProfileForCredentials,
                @QueryParameter String credentialsId,
                @QueryParameter String region,
                @QueryParameter String altEC2Endpoint,
                final @QueryParameter String ami,
                @QueryParameter String roleArn,
                @QueryParameter String roleSessionName)
                throws IOException {
            checkPermission(EC2Cloud.PROVISION);
            AwsCredentialsProvider credentialsProvider = EC2Cloud.createCredentialsProvider(
                    useInstanceProfileForCredentials, credentialsId, roleArn, roleSessionName, region);
            Ec2Client ec2 = AmazonEC2Factory.getInstance()
                    .connect(credentialsProvider, EC2Cloud.parseRegion(region), EC2Cloud.parseEndpoint(altEC2Endpoint));
            try {
                Image img = CloudHelper.getAmiImage(ec2, ami);
                if (img == null) {
                    return FormValidation.error("No such AMI, or not usable with this accessId: " + ami);
                }
                String ownerAlias = img.imageOwnerAlias();
                return FormValidation.ok(img.imageLocation() + (ownerAlias != null ? " by " + ownerAlias : ""));
            } catch (SdkException e) {
                return FormValidation.error(e.getMessage());
            }
        }

        private void checkPermission(Permission p) {
            final EC2Cloud ancestorObject = Stapler.getCurrentRequest2().findAncestorObject(EC2Cloud.class);
            if (ancestorObject != null) {
                ancestorObject.checkPermission(p);
            } else {
                Jenkins.get().checkPermission(p);
            }
        }

        @POST
        public FormValidation doCheckLabelString(@QueryParameter String value, @QueryParameter Node.Mode mode) {
            if (mode == Node.Mode.EXCLUSIVE && (value == null || value.trim().isEmpty())) {
                return FormValidation.warning("You may want to assign labels to this node;"
                        + " it's marked to only run jobs that are exclusively tied to itself or a label.");
            }

            return FormValidation.ok();
        }

        @POST
        public FormValidation doCheckIdleTerminationMinutes(@QueryParameter String value) {
            if (value == null || value.trim().isEmpty()) {
                return FormValidation.ok();
            }
            try {
                int val = Integer.parseInt(value);
                if (val >= -59) {
                    return FormValidation.ok();
                }
            } catch (NumberFormatException nfe) {
            }
            return FormValidation.error("Idle Termination time must be a greater than -59 (or null)");
        }

        @POST
        public FormValidation doCheckMaxTotalUses(@QueryParameter String value) {
            try {
                int val = Integer.parseInt(value);
                if (val >= -1) {
                    return FormValidation.ok();
                }
            } catch (NumberFormatException nfe) {
            }
            return FormValidation.error("Maximum Total Uses must be greater or equal to -1");
        }

        @POST
        public FormValidation doCheckMinimumNumberOfInstances(
                @QueryParameter String value, @QueryParameter String instanceCapStr) {
            if (value == null || value.trim().isEmpty()) {
                return FormValidation.ok();
            }
            try {
                int val = Integer.parseInt(value);
                if (val >= 0) {
                    int instanceCap;
                    try {
                        instanceCap = Integer.parseInt(instanceCapStr);
                    } catch (NumberFormatException ignore) {
                        instanceCap = Integer.MAX_VALUE;
                    }
                    if (val > instanceCap) {
                        return FormValidation.error(
                                "Minimum number of instances must not be larger than AMI Instance Cap %d", instanceCap);
                    }
                    return FormValidation.ok();
                }
            } catch (NumberFormatException ignore) {
            }
            return FormValidation.error("Minimum number of instances must be a non-negative integer (or null)");
        }

        @POST
        public FormValidation doCheckMinimumNoInstancesActiveTimeRangeFrom(@QueryParameter String value) {
            try {
                MinimumNumberOfInstancesTimeRangeConfig.validateLocalTimeString(value);
                return FormValidation.ok();
            } catch (IllegalArgumentException e) {
                return FormValidation.error("Please enter value in format 'h:mm a' or 'HH:mm'");
            }
        }

        @POST
        public FormValidation doCheckMinimumNoInstancesActiveTimeRangeTo(@QueryParameter String value) {
            try {
                MinimumNumberOfInstancesTimeRangeConfig.validateLocalTimeString(value);
                return FormValidation.ok();
            } catch (IllegalArgumentException e) {
                return FormValidation.error("Please enter value in format 'h:mm a' or 'HH:mm'");
            }
        }

        // For some reason, all days will validate against this method so no need to repeat for each day.
        @POST
        public FormValidation doCheckMonday(
                @QueryParameter boolean monday,
                @QueryParameter boolean tuesday,
                @QueryParameter boolean wednesday,
                @QueryParameter boolean thursday,
                @QueryParameter boolean friday,
                @QueryParameter boolean saturday,
                @QueryParameter boolean sunday) {
            if (!(monday || tuesday || wednesday || thursday || friday || saturday || sunday)) {
                return FormValidation.warning(
                        "At least one day should be checked or minimum number of instances won't be active");
            }
            return FormValidation.ok();
        }

        @POST
        public FormValidation doCheckMinimumNumberOfSpareInstances(
                @QueryParameter String value, @QueryParameter String instanceCapStr) {
            if (value == null || value.trim().isEmpty()) {
                return FormValidation.ok();
            }
            try {
                int val = Integer.parseInt(value);
                if (val >= 0) {
                    int instanceCap;
                    try {
                        instanceCap = Integer.parseInt(instanceCapStr);
                    } catch (NumberFormatException ignore) {
                        instanceCap = Integer.MAX_VALUE;
                    }
                    if (val > instanceCap) {
                        return FormValidation.error(
                                "Minimum number of spare instances must not be larger than AMI Instance Cap %d",
                                instanceCap);
                    }
                    return FormValidation.ok();
                }
            } catch (NumberFormatException ignore) {
            }
            return FormValidation.error("Minimum number of spare instances must be a non-negative integer (or null)");
        }

        @POST
        public FormValidation doCheckHotSpareWeight(@QueryParameter String value, @AncestorInPath EC2Cloud cloud) {
            // The warning below reports how the cloud is configured, so only someone who may
            // configure it gets an answer.
            if (!Jenkins.get().hasPermission(Jenkins.ADMINISTER)) {
                return FormValidation.ok();
            }
            if (value == null || value.trim().isEmpty()) {
                return FormValidation.ok();
            }
            int val;
            try {
                val = Integer.parseInt(value);
            } catch (NumberFormatException ignore) {
                return FormValidation.error("Hot spare weight must be a non-negative integer (or null)");
            }
            if (val < 0) {
                return FormValidation.error("Hot spare weight must be a non-negative integer (or null)");
            }
            if (val != 1 && cloud != null && !cloud.isRoundRobinTemplatesByLabel()) {
                return FormValidation.warning(
                        "This weight is ignored until \"Round-robin templates matching the same label\" is enabled on the cloud.");
            }
            return FormValidation.ok();
        }

        @POST
        public FormValidation doCheckInstanceCapStr(@QueryParameter String value) {
            if (value == null || value.trim().isEmpty()) {
                return FormValidation.ok();
            }
            try {
                int val = Integer.parseInt(value);
                if (val > 0) {
                    return FormValidation.ok();
                }
            } catch (NumberFormatException nfe) {
            }
            return FormValidation.error("InstanceCap must be a non-negative integer (or null)");
        }

        /*
         * Validate the Spot Block Duration to be between 0 & 6 hours as specified in the AWS API
         */
        @POST
        public FormValidation doCheckSpotBlockReservationDurationStr(@QueryParameter String value) {
            if (value == null || value.trim().isEmpty()) {
                return FormValidation.ok();
            }
            try {
                int val = Integer.parseInt(value);
                if (val >= 0 && val <= 6) {
                    return FormValidation.ok();
                }
            } catch (NumberFormatException nfe) {
            }
            return FormValidation.error("Spot Block Reservation Duration must be an integer between 0 & 6");
        }

        @POST
        public FormValidation doCheckLaunchTimeoutStr(@QueryParameter String value) {
            if (value == null || value.trim().isEmpty()) {
                return FormValidation.ok();
            }
            try {
                int val = Integer.parseInt(value);
                if (val >= 0) {
                    return FormValidation.ok();
                }
            } catch (NumberFormatException nfe) {
            }
            return FormValidation.error("Launch Timeout must be a non-negative integer (or null)");
        }

        @RequirePOST
        public ListBoxModel doFillZoneItems(
                @QueryParameter boolean useInstanceProfileForCredentials,
                @QueryParameter String credentialsId,
                @QueryParameter String region,
                @QueryParameter String roleArn,
                @QueryParameter String roleSessionName)
                throws IOException, ServletException {
            checkPermission(EC2Cloud.PROVISION);
            AwsCredentialsProvider credentialsProvider = EC2Cloud.createCredentialsProvider(
                    useInstanceProfileForCredentials, credentialsId, roleArn, roleSessionName, region);
            return EC2AbstractSlave.fillZoneItems(credentialsProvider, region);
        }

        public String getDefaultTenancy() {
            // new templates default to the most secure strategy
            return Tenancy.Default.name();
        }

        /*
         * Validate the Spot Max Bid Price to ensure that it is a floating point number >= .001
         */
        @POST
        public FormValidation doCheckSpotMaxBidPrice(@QueryParameter String spotMaxBidPrice) {
            if (SpotConfiguration.normalizeBid(spotMaxBidPrice) != null) {
                return FormValidation.ok();
            }
            return FormValidation.error("Not a correct bid price");
        }

        public String getDefaultConnectionStrategy() {
            return ConnectionStrategy.PRIVATE_IP.name();
        }

        public List<NodePropertyDescriptor> getNodePropertyDescriptors() {
            return NodePropertyDescriptor.for_(NodeProperty.all(), EC2AbstractSlave.class);
        }

        @RequirePOST
        @SuppressWarnings("lgtm[jenkins/no-permission-check]")
        public ListBoxModel doFillTypeItems(@QueryParameter String type) {
            ListBoxModel items = new ListBoxModel();

            List<String> knownValues = InstanceType.knownValues().stream()
                    .map(InstanceType::toString)
                    .sorted()
                    .collect(Collectors.toList());

            for (String value : knownValues) {
                items.add(new ListBoxModel.Option(value, value, Objects.equals(value, type)));
            }

            return items;
        }

        @POST
        public ListBoxModel doFillConnectionStrategyItems(@QueryParameter String connectionStrategy) {
            return Stream.of(ConnectionStrategy.values())
                    .map(v -> {
                        if (v.name().equals(connectionStrategy)) {
                            return new ListBoxModel.Option(v.getDisplayText(), v.name(), true);
                        } else {
                            return new ListBoxModel.Option(v.getDisplayText(), v.name(), false);
                        }
                    })
                    .collect(Collectors.toCollection(ListBoxModel::new));
        }

        @POST
        public FormValidation doCheckConnectionStrategy(@QueryParameter String connectionStrategy) {
            return Stream.of(ConnectionStrategy.values())
                    .filter(v -> v.name().equals(connectionStrategy))
                    .findFirst()
                    .map(s -> FormValidation.ok())
                    .orElse(FormValidation.error("Could not find selected connection strategy"));
        }

        @POST
        public ListBoxModel doFillAssociateIPStrategyItems(@QueryParameter String associateIPStrategy) {
            checkPermission(EC2Cloud.PROVISION);
            return Stream.of(AssociateIPStrategy.values())
                    .map(v -> {
                        if (v.name().equals(associateIPStrategy)) {
                            return new ListBoxModel.Option(v.getDisplayText(), v.name(), true);
                        } else {
                            return new ListBoxModel.Option(v.getDisplayText(), v.name(), false);
                        }
                    })
                    .collect(Collectors.toCollection(ListBoxModel::new));
        }

        @POST
        public FormValidation doCheckAssociateIPStrategy(@QueryParameter String associateIPStrategy) {
            checkPermission(EC2Cloud.PROVISION);
            return Stream.of(AssociateIPStrategy.values())
                    .filter(v -> v.name().equals(associateIPStrategy))
                    .findFirst()
                    .map(s -> FormValidation.ok())
                    .orElse(FormValidation.error("Could not find selected associate IP strategy"));
        }

        public String getDefaultAssociateIPStrategy() {
            return AssociateIPStrategy.DEFAULT.name();
        }

        public String getDefaultHostKeyVerificationStrategy() {
            // new templates default to the most secure strategy
            return HostKeyVerificationStrategyEnum.CHECK_NEW_HARD.name();
        }

        @POST
        public ListBoxModel doFillHostKeyVerificationStrategyItems(@QueryParameter String hostKeyVerificationStrategy) {
            return Stream.of(HostKeyVerificationStrategyEnum.values())
                    .map(v -> {
                        if (v.name().equals(hostKeyVerificationStrategy)) {
                            return new ListBoxModel.Option(v.getDisplayText(), v.name(), true);
                        } else {
                            return new ListBoxModel.Option(v.getDisplayText(), v.name(), false);
                        }
                    })
                    .collect(Collectors.toCollection(ListBoxModel::new));
        }

        @POST
        public FormValidation doCheckHostKeyVerificationStrategy(@QueryParameter String hostKeyVerificationStrategy) {
            Stream<HostKeyVerificationStrategyEnum> stream = Stream.of(HostKeyVerificationStrategyEnum.values());
            Stream<HostKeyVerificationStrategyEnum> filteredStream =
                    stream.filter(v -> v.name().equals(hostKeyVerificationStrategy));
            Optional<HostKeyVerificationStrategyEnum> matched = filteredStream.findFirst();
            Optional<FormValidation> okResult = matched.map(s -> FormValidation.ok());
            return okResult.orElse(FormValidation.error(
                    String.format("Could not find selected host key verification (%s)", hostKeyVerificationStrategy)));
        }

        @POST
        public ListBoxModel doFillTenancyItems(@QueryParameter String tenancy) {
            return Stream.of(Tenancy.values())
                    .map(v -> {
                        if (v.name().equals(tenancy)) {
                            return new ListBoxModel.Option(v.name(), v.name(), true);
                        } else {
                            return new ListBoxModel.Option(v.name(), v.name(), false);
                        }
                    })
                    .collect(Collectors.toCollection(ListBoxModel::new));
        }

        public String getDefaultEbsEncryptRootVolume() {
            return EbsEncryptRootVolume.DEFAULT.name();
        }

        @POST
        public ListBoxModel doFillEbsEncryptRootVolumeItems(@QueryParameter String ebsEncryptRootVolume) {
            return Stream.of(EbsEncryptRootVolume.values())
                    .map(v -> {
                        if (v.name().equals(ebsEncryptRootVolume)) {
                            return new ListBoxModel.Option(v.getDisplayText(), v.name(), true);
                        } else {
                            return new ListBoxModel.Option(v.getDisplayText(), v.name(), false);
                        }
                    })
                    .collect(Collectors.toCollection(ListBoxModel::new));
        }

        @POST
        public FormValidation doEbsEncryptRootVolume(@QueryParameter String ebsEncryptRootVolume) {
            Stream<EbsEncryptRootVolume> stream = Stream.of(EbsEncryptRootVolume.values());
            Stream<EbsEncryptRootVolume> filteredStream =
                    stream.filter(v -> v.name().equals(ebsEncryptRootVolume));
            Optional<EbsEncryptRootVolume> matched = filteredStream.findFirst();
            Optional<FormValidation> okResult = matched.map(s -> FormValidation.ok());
            return okResult.orElse(
                    FormValidation.error(String.format("Could not find selected option (%s)", ebsEncryptRootVolume)));
        }

        @RequirePOST
        public FormValidation doCheckEnclaveEnabled(
                @QueryParameter boolean enclaveEnabled,
                @QueryParameter String type,
                @QueryParameter boolean useInstanceProfileForCredentials,
                @QueryParameter String credentialsId,
                @QueryParameter String region,
                @QueryParameter String altEC2Endpoint,
                @QueryParameter String roleArn,
                @QueryParameter String roleSessionName) {
            checkPermission(EC2Cloud.PROVISION);
            if (enclaveEnabled && type != null && !type.isEmpty()) {
                AwsCredentialsProvider credentialsProvider = EC2Cloud.createCredentialsProvider(
                        useInstanceProfileForCredentials, credentialsId, roleArn, roleSessionName, region);
                Ec2Client ec2 = AmazonEC2Factory.getInstance()
                        .connect(
                                credentialsProvider,
                                EC2Cloud.parseRegion(region),
                                EC2Cloud.parseEndpoint(altEC2Endpoint));
                DescribeInstanceTypesRequest request = DescribeInstanceTypesRequest.builder()
                        .instanceTypes(InstanceType.fromValue(type))
                        .build();
                DescribeInstanceTypesResponse response = ec2.describeInstanceTypes(request);
                for (InstanceTypeInfo instanceTypeInfo : response.instanceTypes()) {
                    if (!InstanceTypeHypervisor.UNKNOWN_TO_SDK_VERSION.equals(instanceTypeInfo.hypervisor())
                            && !InstanceTypeHypervisor.NITRO.equals(instanceTypeInfo.hypervisor())) {
                        return FormValidation.error("The selected instance type does not use the AWS Nitro System.");
                    }
                    if (NitroEnclavesSupport.UNSUPPORTED.equals(instanceTypeInfo.nitroEnclavesSupport())) {
                        return FormValidation.error("The selected instance type does not support AWS Nitro Enclaves.");
                    }
                }
            }
            return FormValidation.ok();
        }

        public FormValidation doCheckNestedVirtualizationEnabled(@QueryParameter boolean nestedVirtualizationEnabled) {
            if (nestedVirtualizationEnabled) {
                return FormValidation.warning(
                        "Nested virtualization is only supported on specific instance families (for example C8i, M8i, R8i)"
                                + " and requires an AMI with a compatible L1 hypervisor (KVM or Hyper-V)."
                                + " Enabling it automatically disables Virtual Secure Mode (VSM).");
            }
            return FormValidation.ok();
        }
    }
}
