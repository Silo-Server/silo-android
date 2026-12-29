package org.siloserver.silo.libass;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public final class AssOverlayRenderConfigTest {

    @Test
    public void selectsTiersFromDeviceRamAndHeap() {
        AssOverlayRenderConfig lowRamFlag = AssOverlayRenderConfig.forDevice(true, 8_000_000_000L, 512);
        assertEquals(AssOverlayRenderConfig.Tier.LOW_RAM, lowRamFlag.tier());
        assertEquals(32, lowRamFlag.cacheSizeMb());
        assertEquals(AssOverlayRenderConfig.MAX_PIXELS_720P, lowRamFlag.maxRenderPixels());

        AssOverlayRenderConfig tvStick2Gb = AssOverlayRenderConfig.forDevice(false, 2_000_000_000L, 256);
        assertEquals(AssOverlayRenderConfig.Tier.LOW_RAM, tvStick2Gb.tier());

        AssOverlayRenderConfig midDevice4Gb = AssOverlayRenderConfig.forDevice(false, 4_000_000_000L, 256);
        assertEquals(AssOverlayRenderConfig.Tier.MID, midDevice4Gb.tier());
        assertEquals(64, midDevice4Gb.cacheSizeMb());
        assertEquals(AssOverlayRenderConfig.MAX_PIXELS_1080P, midDevice4Gb.maxRenderPixels());

        AssOverlayRenderConfig highDevice8GbStandardHeap =
                AssOverlayRenderConfig.forDevice(false, 8_000_000_000L, 256);
        assertEquals(AssOverlayRenderConfig.Tier.HIGH, highDevice8GbStandardHeap.tier());
        assertEquals(128, highDevice8GbStandardHeap.cacheSizeMb());

        AssOverlayRenderConfig highDevice8Gb = AssOverlayRenderConfig.forDevice(false, 8_000_000_000L, 512);
        assertEquals(AssOverlayRenderConfig.Tier.HIGH, highDevice8Gb.tier());
        assertEquals(128, highDevice8Gb.cacheSizeMb());
        assertEquals(AssOverlayRenderConfig.MAX_PIXELS_1080P, highDevice8Gb.maxRenderPixels());

        AssOverlayRenderConfig unknownDevice = AssOverlayRenderConfig.forDevice(false, 0L, 0);
        assertEquals(AssOverlayRenderConfig.Tier.MID, unknownDevice.tier());
    }

    @Test
    public void computeRenderSizeCapsAndAlignsToEvenDimensions() {
        AssOverlayRenderConfig mid = AssOverlayRenderConfig.standard();

        // 4K 16:9 downscales cleanly to 1920x1080.
        AssOverlayRenderConfig.RenderSize fourK = mid.computeRenderSize(3840, 2160);
        assertEquals(1920, fourK.width);
        assertEquals(1080, fourK.height);

        // Odd input aligns down to even dimensions.
        AssOverlayRenderConfig.RenderSize odd = mid.computeRenderSize(1281, 721);
        assertEquals(1280, odd.width);
        assertEquals(720, odd.height);

        // Quality scale applies cleanly before pixel cap.
        AssOverlayRenderConfig.RenderSize scaled = mid.computeRenderSize(1920, 1080, 0.5f);
        assertEquals(960, scaled.width);
        assertEquals(540, scaled.height);

        // Low-RAM 720p cap constrains 1080p surface to 1280x720.
        AssOverlayRenderConfig low = AssOverlayRenderConfig.forDevice(true, 1_500_000_000L, 128);
        AssOverlayRenderConfig.RenderSize cappedLow = low.computeRenderSize(1920, 1080);
        assertEquals(1280, cappedLow.width);
        assertEquals(720, cappedLow.height);

        // Non-positive dimensions return 0x0.
        AssOverlayRenderConfig.RenderSize empty = mid.computeRenderSize(0, 1080);
        assertEquals(0, empty.width);
        assertEquals(0, empty.height);
    }
}
