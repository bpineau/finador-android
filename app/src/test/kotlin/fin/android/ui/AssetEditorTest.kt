package fin.android.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class AssetEditorTest {
    @Test fun withholdingPercentFormatsCommonFractionsWithoutBinaryNoise() {
        assertEquals("15", withholdingPercent(0.15))
        assertEquals("12.8", withholdingPercent(0.128))
        assertEquals("30", withholdingPercent(0.3))
        assertEquals("0", withholdingPercent(0.0))
        assertEquals("100", withholdingPercent(1.0))
    }
}
