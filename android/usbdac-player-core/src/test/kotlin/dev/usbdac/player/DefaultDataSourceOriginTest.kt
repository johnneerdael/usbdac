package dev.usbdac.player

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(UnstableApi::class)
class DefaultDataSourceOriginTest {
    @Test fun authorityIsTiedToTheExactFactoryInstance() {
        val first = DataSource.Factory { throw AssertionError("must not open") }
        val other = DataSource.Factory { throw AssertionError("must not open") }
        val origin = DefaultDataSourceOrigin(first)
        assertTrue(origin.authorizes(first))
        assertFalse(origin.authorizes(other))
    }
}
