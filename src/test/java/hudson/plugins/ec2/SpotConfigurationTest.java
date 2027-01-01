package hudson.plugins.ec2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import hudson.plugins.ec2.util.AmazonEC2FactoryMockImpl;
import hudson.util.FormValidation;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;
import org.mockito.ArgumentCaptor;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.DescribeAvailabilityZonesResponse;
import software.amazon.awssdk.services.ec2.model.DescribeSpotPriceHistoryRequest;
import software.amazon.awssdk.services.ec2.model.DescribeSpotPriceHistoryResponse;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.SpotPrice;

@WithJenkins
class SpotConfigurationTest {

    private JenkinsRule r;
    private Ec2Client ec2;
    private SpotConfiguration.DescriptorImpl descriptor;

    @BeforeEach
    void setUp(JenkinsRule rule) {
        r = rule;
        ec2 = AmazonEC2FactoryMockImpl.createAmazonEC2Mock();
        AmazonEC2FactoryMockImpl.mock = ec2;
        when(ec2.describeAvailabilityZones())
                .thenReturn(DescribeAvailabilityZonesResponse.builder().build());
        descriptor = new SpotConfiguration.DescriptorImpl();
    }

    private static SpotPrice price(String az, String os, String price, Instant timestamp) {
        return SpotPrice.builder()
                .availabilityZone(az)
                .productDescription(os)
                .spotPrice(price)
                .timestamp(timestamp)
                .build();
    }

    private FormValidation checkCurrentSpotPrice(
            String spotPriceRegion, String region, String altEC2Endpoint, String zone, String type) throws Exception {
        return descriptor.doCurrentSpotPrice(
                false, "", region, spotPriceRegion, altEC2Endpoint, type, zone, "", "", "");
    }

    @Test
    void showsAllAzAndOsPricesWhenAmiIsNotProvided() throws Exception {
        Instant now = Instant.now();
        when(ec2.describeSpotPriceHistory(any(DescribeSpotPriceHistoryRequest.class)))
                .thenReturn(DescribeSpotPriceHistoryResponse.builder()
                        .spotPriceHistory(Arrays.asList(
                                price("us-west-2a", "Linux/UNIX", "0.010400", now),
                                price("us-west-2b", "Linux/UNIX", "0.012300", now),
                                price("us-west-2a", "Windows", "0.041200", now)))
                        .build());

        FormValidation result = checkCurrentSpotPrice("us-west-2", "us-east-1", null, null, "t3.micro");

        assertEquals(FormValidation.Kind.OK, result.kind);
        assertTrue(result.getMessage().contains("us-west-2a (Linux/UNIX): $0.010"), result.getMessage());
        assertTrue(result.getMessage().contains("us-west-2b (Linux/UNIX): $0.012"), result.getMessage());
        assertTrue(result.getMessage().contains("us-west-2a (Windows): $0.041"), result.getMessage());
        assertTrue(result.getMessage().contains("in us-west-2 region"), result.getMessage());

        ArgumentCaptor<DescribeSpotPriceHistoryRequest> captor =
                ArgumentCaptor.forClass(DescribeSpotPriceHistoryRequest.class);
        verify(ec2).describeSpotPriceHistory(captor.capture());
        assertTrue(captor.getValue().productDescriptions().isEmpty());
        assertEquals(Integer.valueOf(100), captor.getValue().maxResults());
        assertNull(captor.getValue().startTime());
    }

    @Test
    void followsPaginationToCollectAllPrices() throws Exception {
        Instant now = Instant.now();
        when(ec2.describeSpotPriceHistory(any(DescribeSpotPriceHistoryRequest.class)))
                .thenReturn(DescribeSpotPriceHistoryResponse.builder()
                        .spotPriceHistory(Collections.singletonList(price("us-east-1a", "Linux/UNIX", "0.010300", now)))
                        .nextToken("page-2")
                        .build())
                .thenReturn(DescribeSpotPriceHistoryResponse.builder()
                        .spotPriceHistory(Collections.singletonList(price("us-east-1b", "Linux/UNIX", "0.011300", now)))
                        .build());

        FormValidation result = checkCurrentSpotPrice(null, "us-east-1", null, null, "t3.micro");

        assertEquals(FormValidation.Kind.OK, result.kind);
        assertTrue(result.getMessage().contains("us-east-1a (Linux/UNIX): $0.010"), result.getMessage());
        assertTrue(result.getMessage().contains("us-east-1b (Linux/UNIX): $0.011"), result.getMessage());
        verify(ec2, times(2)).describeSpotPriceHistory(any(DescribeSpotPriceHistoryRequest.class));
    }

    @Test
    void showsLatestPricePerAzAndOsWhenHistoryHasMultipleTimestamps() throws Exception {
        Instant earlier = Instant.now().minusSeconds(3600);
        Instant now = Instant.now();
        when(ec2.describeSpotPriceHistory(any(DescribeSpotPriceHistoryRequest.class)))
                .thenReturn(DescribeSpotPriceHistoryResponse.builder()
                        .spotPriceHistory(Arrays.asList(
                                price("us-east-1a", "Linux/UNIX", "0.009900", earlier),
                                price("us-east-1a", "Linux/UNIX", "0.015600", now)))
                        .build());

        FormValidation result = checkCurrentSpotPrice(null, "us-east-1", null, null, "t3.micro");

        assertEquals(FormValidation.Kind.OK, result.kind);
        assertTrue(result.getMessage().contains("us-east-1a (Linux/UNIX): $0.015"), result.getMessage());
        assertFalse(result.getMessage().contains("$0.009"), result.getMessage());
    }

    @Test
    void invalidInstanceTypeFailsBeforeCallingAws() throws Exception {
        FormValidation result = checkCurrentSpotPrice("us-west-2", "us-east-1", null, null, "not.a.type");

        assertEquals(FormValidation.Kind.ERROR, result.kind);
        assertEquals("Could not resolve instance type: not.a.type", result.getMessage());
        verify(ec2, times(0)).describeAvailabilityZones();
        verify(ec2, times(0)).describeSpotPriceHistory(any(DescribeSpotPriceHistoryRequest.class));
    }

    @Test
    void unknownRegionReturnsValidationError() throws Exception {
        assertEquals(FormValidation.Kind.ERROR, descriptor.doCheckSpotPriceRegion("us-west-22", null).kind);
        assertEquals(FormValidation.Kind.OK, descriptor.doCheckSpotPriceRegion("us-west-2", null).kind);
        assertEquals(
                FormValidation.Kind.OK,
                descriptor.doCheckSpotPriceRegion("custom-region", "https://ec2.example.com").kind);
        assertEquals(
                FormValidation.Kind.ERROR,
                checkCurrentSpotPrice("us-west-22", "us-east-1", null, null, "t3.micro").kind);
    }

    @Test
    void credentialFailureIsReportedAsFormValidationError() throws Exception {
        when(ec2.describeAvailabilityZones())
                .thenThrow(Ec2Exception.builder()
                        .message("The AWS Access Key Id you provided does not exist in our records.")
                        .statusCode(401)
                        .build());

        FormValidation result = checkCurrentSpotPrice("us-west-2", "us-east-1", null, "us-west-2a", "t3.micro");

        assertEquals(FormValidation.Kind.ERROR, result.kind);
        assertTrue(result.getMessage().contains("The AWS Access Key Id you provided"), result.getMessage());
    }

    @Test
    void sdkClientExceptionIsReportedAsFormValidationError() throws Exception {
        when(ec2.describeSpotPriceHistory(any(DescribeSpotPriceHistoryRequest.class)))
                .thenThrow(SdkClientException.create("Unable to execute HTTP request: connect timed out"));

        FormValidation result = checkCurrentSpotPrice("us-west-2", "us-east-1", null, null, "t3.micro");

        assertEquals(FormValidation.Kind.ERROR, result.kind);
        assertTrue(result.getMessage().contains("connect timed out"), result.getMessage());
    }

    @Test
    void reportsErrorWhenNoPricesReturned() throws Exception {
        when(ec2.describeSpotPriceHistory(any(DescribeSpotPriceHistoryRequest.class)))
                .thenReturn(DescribeSpotPriceHistoryResponse.builder().build());

        FormValidation result = checkCurrentSpotPrice("us-west-2", "us-east-1", null, null, "t3.micro");

        assertEquals(FormValidation.Kind.ERROR, result.kind);
        assertEquals("Could not retrieve current Spot price", result.getMessage());
    }

    @Test
    void beforeVsAfterRenderingForSameAwsResponse() throws Exception {
        // Simulates AWS returning one current price per AZ x OS (plus an older history entry).
        Instant now = Instant.parse("2026-12-28T10:00:00Z");
        SpotPrice first = price("us-west-2a", "Linux/UNIX", "0.010300", now);
        List<SpotPrice> history = Arrays.asList(
                first,
                price("us-west-2b", "Linux/UNIX", "0.012300", now),
                price("us-west-2c", "Linux/UNIX", "0.011300", now),
                price("us-west-2a", "Windows", "0.041200", now),
                price("us-west-2b", "Windows", "0.043200", now),
                price("us-west-2c", "Windows", "0.042200", now));

        when(ec2.describeSpotPriceHistory(any(DescribeSpotPriceHistoryRequest.class)))
                .thenReturn(DescribeSpotPriceHistoryResponse.builder()
                        .spotPriceHistory(history)
                        .build());

        // BEFORE: master's algorithm took result.spotPriceHistory().get(0) and stripped 3 chars.
        String beforeMessage = "The current Spot price for a t3.micro in the us-west-2 region is $"
                + first.spotPrice().substring(0, first.spotPrice().length() - 3);

        // AFTER: run the actual descriptor on the exact same AWS response.
        FormValidation after = checkCurrentSpotPrice("us-west-2", "us-east-1", null, null, "t3.micro");

        System.out.println("===== BEFORE (master) =====");
        System.out.println(beforeMessage);
        System.out.println("===== AFTER (patch) =====");
        System.out.println(after.getMessage());
        System.out.println("==========================");

        assertEquals(FormValidation.Kind.OK, after.kind);
        assertEquals(
                "Current Spot prices for t3.micro in us-west-2 region:<br>"
                        + "us-west-2a (Linux/UNIX): $0.0103<br>"
                        + "us-west-2a (Windows): $0.0412<br>"
                        + "us-west-2b (Linux/UNIX): $0.0123<br>"
                        + "us-west-2b (Windows): $0.0432<br>"
                        + "us-west-2c (Linux/UNIX): $0.0113<br>"
                        + "us-west-2c (Windows): $0.0422",
                after.getMessage());
        assertFalse(after.getMessage().contains("us-east-1"));
    }

    @Test
    void doesNotQueryAvailabilityZonesWhenZoneIsBlank() throws Exception {
        when(ec2.describeSpotPriceHistory(any(DescribeSpotPriceHistoryRequest.class)))
                .thenReturn(DescribeSpotPriceHistoryResponse.builder()
                        .spotPriceHistory(Collections.singletonList(
                                price("eu-central-1a", "Linux/UNIX", "0.011300", Instant.now())))
                        .build());

        FormValidation result = checkCurrentSpotPrice("eu-central-1", "us-east-1", null, null, "t3.micro");

        assertEquals(FormValidation.Kind.OK, result.kind);
        assertTrue(result.getMessage().contains("eu-central-1a (Linux/UNIX): $0.011"), result.getMessage());
        verify(ec2, times(0)).describeAvailabilityZones();
    }
}
