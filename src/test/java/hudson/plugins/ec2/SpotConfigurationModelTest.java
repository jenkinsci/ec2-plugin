package hudson.plugins.ec2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

class SpotConfigurationModelTest {

    @Test
    void spotPriceRegionIsPersistedAndBlankIsNormalized() {
        SpotConfiguration config = new SpotConfiguration(true);
        assertNull(config.getSpotPriceRegion());

        config.setSpotPriceRegion("  ap-south-1  ");
        assertEquals("ap-south-1", config.getSpotPriceRegion());

        config.setSpotPriceRegion("");
        assertNull(config.getSpotPriceRegion());
    }

    @Test
    void equalsAndHashCodeTreatBlankAndNullRegionIdentically() {
        SpotConfiguration a = new SpotConfiguration(true);
        SpotConfiguration b = new SpotConfiguration(true);
        b.setSpotPriceRegion("");
        assertEquals(a, b);
        assertEquals(a.hashCode(), b.hashCode());

        b.setSpotPriceRegion("ap-south-1");
        assertFalse(a.equals(b));
    }

    @Test
    void formatSpotPriceStripsInsignificantTrailingZeros() {
        assertEquals("0.0123", SpotConfiguration.formatSpotPrice("0.012300"));
        assertEquals("1.234", SpotConfiguration.formatSpotPrice("1.234000"));
        assertEquals("0.5", SpotConfiguration.formatSpotPrice("0.500000"));
        assertEquals("0.0123", SpotConfiguration.formatSpotPrice("0.0123"));
        assertEquals("bad", SpotConfiguration.formatSpotPrice("bad"));
    }
}
