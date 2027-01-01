package hudson.plugins.ec2;

import hudson.Extension;
import hudson.Functions;
import hudson.model.AbstractDescribableImpl;
import hudson.model.Descriptor;
import hudson.plugins.ec2.util.AmazonEC2Factory;
import hudson.util.FormValidation;
import jakarta.servlet.ServletException;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;
import org.kohsuke.stapler.QueryParameter;
import org.kohsuke.stapler.interceptor.RequirePOST;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.DescribeSpotPriceHistoryRequest;
import software.amazon.awssdk.services.ec2.model.DescribeSpotPriceHistoryResponse;
import software.amazon.awssdk.services.ec2.model.InstanceType;
import software.amazon.awssdk.services.ec2.model.SpotPrice;

public final class SpotConfiguration extends AbstractDescribableImpl<SpotConfiguration> {
    /** Upper bound on DescribeSpotPriceHistory pages to avoid unbounded API calls from one UI click. */
    static final int MAX_PRICE_HISTORY_PAGES = 20;

    public final boolean useBidPrice;
    private String spotMaxBidPrice;
    private boolean fallbackToOndemand;
    private int spotBlockReservationDuration;
    private String spotPriceRegion;

    @Deprecated
    public SpotConfiguration(
            boolean useBidPrice,
            String spotMaxBidPrice,
            boolean fallbackToOndemand,
            String spotBlockReservationDurationStr) {
        this.useBidPrice = useBidPrice;
        this.spotMaxBidPrice = spotMaxBidPrice;
        this.fallbackToOndemand = fallbackToOndemand;
        if (null == spotBlockReservationDurationStr || spotBlockReservationDurationStr.isEmpty()) {
            this.spotBlockReservationDuration = 0;
        } else {
            this.spotBlockReservationDuration = Integer.parseInt(spotBlockReservationDurationStr);
        }
    }

    @DataBoundConstructor
    public SpotConfiguration(boolean useBidPrice) {
        this.useBidPrice = useBidPrice;
        this.spotMaxBidPrice = "";
    }

    public String getSpotMaxBidPrice() {
        return spotMaxBidPrice;
    }

    @DataBoundSetter
    public void setSpotMaxBidPrice(String spotMaxBidPrice) {
        this.spotMaxBidPrice = spotMaxBidPrice;
    }

    public boolean getFallbackToOndemand() {
        return fallbackToOndemand;
    }

    @DataBoundSetter
    public void setFallbackToOndemand(boolean fallbackToOndemand) {
        this.fallbackToOndemand = fallbackToOndemand;
    }

    public int getSpotBlockReservationDuration() {
        return spotBlockReservationDuration;
    }

    @DataBoundSetter
    public void setSpotBlockReservationDuration(int spotBlockReservationDuration) {
        this.spotBlockReservationDuration = spotBlockReservationDuration;
    }

    /**
     * Region used only when checking the current Spot price. When blank, the cloud's region is used.
     * Blank form submissions are normalized to {@code null} so that existing configurations compare equal
     * after a UI round-trip.
     */
    public String getSpotPriceRegion() {
        return spotPriceRegion;
    }

    @DataBoundSetter
    public void setSpotPriceRegion(String spotPriceRegion) {
        this.spotPriceRegion = spotPriceRegion == null || spotPriceRegion.isBlank() ? null : spotPriceRegion.trim();
    }

    @Override
    public boolean equals(Object obj) {
        if (obj == null || (this.getClass() != obj.getClass())) {
            return false;
        }
        final SpotConfiguration config = (SpotConfiguration) obj;

        String normalizedBid = normalizeBid(this.spotMaxBidPrice);
        String otherNormalizedBid = normalizeBid(config.spotMaxBidPrice);
        boolean normalizedBidsAreEqual = Objects.equals(normalizedBid, otherNormalizedBid);
        boolean blockReservationIsEqual = true;
        if (this.spotBlockReservationDuration != config.spotBlockReservationDuration) {
            blockReservationIsEqual = false;
        }

        return this.useBidPrice == config.useBidPrice
                && this.fallbackToOndemand == config.fallbackToOndemand
                && normalizedBidsAreEqual
                && blockReservationIsEqual
                && Objects.equals(this.spotPriceRegion, config.spotPriceRegion);
    }

    @Override
    public int hashCode() {
        return Objects.hash(useBidPrice, spotMaxBidPrice, fallbackToOndemand, spotPriceRegion);
    }

    /**
     * Check if the specified value is a valid bid price to make a Spot request and return the normalized string for the
     * float of the specified bid Bids must be &gt;= .001
     *
     * @param bid - price to check
     * @return The normalized string for a Float if possible, otherwise null
     */
    public static String normalizeBid(String bid) {
        try {
            float spotPrice = Float.parseFloat(bid);

            /* The specified bid price cannot be less than 0.001 */
            if (spotPrice < 0.001) {
                return null;
            }
            return Float.toString(spotPrice);
        } catch (NumberFormatException ex) {
            return null;
        }
    }

    /** Strip insignificant trailing zeros from AWS Spot prices (e.g. {@code 0.012300 -> 0.012}). */
    static String formatSpotPrice(String rawPrice) {
        if (rawPrice == null) {
            return null;
        }
        try {
            return new BigDecimal(rawPrice).stripTrailingZeros().toPlainString();
        } catch (NumberFormatException ex) {
            return rawPrice;
        }
    }

    @Extension
    public static class DescriptorImpl extends Descriptor<SpotConfiguration> {
        @Override
        public String getDisplayName() {
            return "spotConfig";
        }

        /** Validate the optional Spot price region before the user clicks the check button. */
        @RequirePOST
        public FormValidation doCheckSpotPriceRegion(
                @QueryParameter String value, @QueryParameter String altEC2Endpoint)
                throws IOException, ServletException {
            Functions.checkPermission(EC2Cloud.PROVISION);
            if (value == null || value.isBlank()) {
                return FormValidation.ok();
            }
            if (EC2Cloud.parseEndpoint(altEC2Endpoint) != null) {
                // A custom endpoint may serve regions unknown to the AWS SDK in use.
                return FormValidation.ok();
            }
            if (EC2Cloud.parseRegion(value.trim()) == null) {
                return FormValidation.error("Unknown AWS region: " + value.trim());
            }
            return FormValidation.ok();
        }

        /*
         * Check the current Spot price of the selected instance type for the selected region
         */
        @RequirePOST
        public FormValidation doCurrentSpotPrice(
                @QueryParameter boolean useInstanceProfileForCredentials,
                @QueryParameter String credentialsId,
                @QueryParameter String region,
                @QueryParameter String spotPriceRegion,
                @QueryParameter String altEC2Endpoint,
                @QueryParameter String type,
                @QueryParameter String zone,
                @QueryParameter String roleArn,
                @QueryParameter String roleSessionName,
                @QueryParameter String ami)
                throws IOException, ServletException {

            Functions.checkPermission(EC2Cloud.PROVISION);

            InstanceType ec2Type = InstanceType.fromValue(type);
            if (ec2Type == null || ec2Type == InstanceType.UNKNOWN_TO_SDK_VERSION) {
                return FormValidation.error("Could not resolve instance type: " + type);
            }

            // A region entered in the spot configuration takes precedence over the cloud's region.
            String effectiveRegion =
                    spotPriceRegion != null && !spotPriceRegion.isBlank() ? spotPriceRegion.trim() : region;
            if (effectiveRegion == null || effectiveRegion.isBlank()) {
                effectiveRegion = EC2Cloud.DEFAULT_EC2_HOST;
            }

            URI endpoint = EC2Cloud.parseEndpoint(altEC2Endpoint);
            Region parsedRegion = EC2Cloud.parseRegion(effectiveRegion);
            if (endpoint == null && parsedRegion == null) {
                return FormValidation.error("Unknown AWS region: " + effectiveRegion);
            }

            String zoneStr = effectiveRegion + " region";
            boolean filterByZone = false;
            AwsCredentialsProvider credentialsProvider;
            Ec2Client ec2;
            try {
                credentialsProvider = EC2Cloud.createCredentialsProvider(
                        useInstanceProfileForCredentials, credentialsId, roleArn, roleSessionName, effectiveRegion);
                ec2 = AmazonEC2Factory.getInstance().connect(credentialsProvider, parsedRegion, endpoint);

                // Only query AZs when the user specified a zone; otherwise AWS returns prices for all AZs.
                if (zone != null
                        && !zone.isBlank()
                        && CloudHelper.getAvailabilityZones(ec2).contains(zone)) {
                    zoneStr = zone + " availability zone";
                    filterByZone = true;
                }

                DescribeSpotPriceHistoryRequest.Builder requestBuilder = DescribeSpotPriceHistoryRequest.builder()
                        .instanceTypes(ec2Type)
                        .maxResults(100);
                if (filterByZone) {
                    requestBuilder.availabilityZone(zone);
                }

                Map<String, SpotPrice> latestByAzAndOs = new LinkedHashMap<>();
                String nextToken = null;
                for (int page = 0; page < MAX_PRICE_HISTORY_PAGES; page++) {
                    if (nextToken != null) {
                        requestBuilder.nextToken(nextToken);
                    }
                    DescribeSpotPriceHistoryResponse result = ec2.describeSpotPriceHistory(requestBuilder.build());
                    for (SpotPrice price : result.spotPriceHistory()) {
                        String key = price.availabilityZone() + " / " + price.productDescription();
                        SpotPrice existing = latestByAzAndOs.get(key);
                        if (existing == null
                                || (price.timestamp() != null
                                        && (existing.timestamp() == null
                                                || price.timestamp().isAfter(existing.timestamp())))) {
                            latestByAzAndOs.put(key, price);
                        }
                    }
                    nextToken = result.nextToken();
                    if (nextToken == null || nextToken.isEmpty()) {
                        break;
                    }
                }

                if (latestByAzAndOs.isEmpty()) {
                    return FormValidation.error("Could not retrieve current Spot price");
                }
                return formatSpotPrices(type, zoneStr, latestByAzAndOs.values());
            } catch (SdkException e) {
                return FormValidation.error("Could not retrieve current Spot price: " + e.getMessage());
            } catch (IllegalArgumentException e) {
                return FormValidation.error("Could not retrieve current Spot price: " + e.getMessage());
            }
        }

        /**
         * Renders the latest price for every availability zone / OS combination returned by AWS, instead of picking an
         * arbitrary first entry. AWS does not filter by OS when no AMI is provided, so showing all combinations avoids
         * reporting a price for an unknown AZ or platform.
         */
        private static FormValidation formatSpotPrices(String type, String zoneStr, Collection<SpotPrice> prices) {
            List<String> entries = new ArrayList<>();
            prices.stream()
                    .sorted(Comparator.comparing(SpotPrice::availabilityZone)
                            .thenComparing(SpotPrice::productDescription))
                    .forEach(price -> entries.add(price.availabilityZone()
                            + " ("
                            + price.productDescription()
                            + "): $"
                            + formatSpotPrice(price.spotPrice())));

            StringBuilder message = new StringBuilder("Current Spot prices for ")
                    .append(type)
                    .append(" in ")
                    .append(zoneStr)
                    .append(":");
            for (String entry : entries) {
                message.append("\n").append(entry);
            }
            return FormValidation.ok(message.toString());
        }
    }
}
