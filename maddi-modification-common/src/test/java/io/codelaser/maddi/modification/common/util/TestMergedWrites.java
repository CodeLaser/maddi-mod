package io.codelaser.maddi.modification.common.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.codelaser.maddi.cst.api.analysis.Property;
import io.codelaser.maddi.cst.api.analysis.PropertyValueMap;
import io.codelaser.maddi.cst.api.analysis.Value;
import io.codelaser.maddi.cst.impl.analysis.AnalysisAccessRecorder;
import io.codelaser.maddi.cst.impl.analysis.PropertyImpl;
import io.codelaser.maddi.cst.impl.analysis.PropertyValueMapImpl;
import io.codelaser.maddi.cst.impl.analysis.ValueImpl.BoolImpl;

/** CodeLaser/maddi-mod#285: a verdict that is written does not make the link cache's recording unusable. */
public class TestMergedWrites {
    private static final Property P = PropertyImpl.UNMODIFIED_PARAMETER;
    private boolean before;

    @BeforeEach
    public void on() {
        before = TolerantWrite.mergedWrites;
        TolerantWrite.mergedWrites = true;
        AnalysisAccessRecorder.arm();
    }

    @AfterEach
    public void restore() {
        TolerantWrite.mergedWrites = before;
    }

    private static PropertyValueMap map(Value.Bool initial) {
        PropertyValueMap map = new PropertyValueMapImpl();
        if (initial != null) map.set(P, initial);
        return map;
    }

    private static AnalysisAccessRecorder.Recording write(PropertyValueMap map, Value.Bool value, boolean changes) {
        AnalysisAccessRecorder.Recording recording = AnalysisAccessRecorder.start();
        boolean changed = TolerantWrite.setAllowControlledOverwrite(map, P, value);
        AnalysisAccessRecorder.stop(recording);
        assertEquals(changes, changed);
        return recording;
    }

    @Test
    public void firstWriteAndRaise() {
        for (Value.Bool initial : new Value.Bool[]{null, BoolImpl.FALSE}) {
            PropertyValueMap map = map(initial);
            AnalysisAccessRecorder.Recording recording = write(map, BoolImpl.TRUE, true);
            assertNull(recording.unusable());
            assertNull(recording.firstChange(null));
            // the value left behind is checked: another one, and the recording no longer holds
            map.overwrite(P, BoolImpl.FALSE);
            assertNotNull(recording.firstChange(null));
        }
        PropertyValueMap map = map(null);
        AnalysisAccessRecorder.Recording recording = write(map, BoolImpl.FALSE, true);
        assertNull(recording.unusable());
        map.overwrite(P, BoolImpl.TRUE);
        assertNotNull(recording.firstChange(null));
    }

    @Test
    public void unchangedAndRefused() {
        for (Value.Bool value : new Value.Bool[]{BoolImpl.TRUE, BoolImpl.FALSE}) {
            PropertyValueMap map = map(BoolImpl.TRUE);
            AnalysisAccessRecorder.Recording recording = write(map, value, false);
            assertEquals(BoolImpl.TRUE, map.getOrDefault(P, BoolImpl.FALSE));
            assertNull(recording.firstChange(null));
            // the old value decided the outcome, so it is an input
            map.overwrite(P, BoolImpl.FALSE);
            assertNotNull(recording.firstChange(null));
        }
    }

    @Test
    public void readBefore() {
        PropertyValueMap map = map(BoolImpl.FALSE);
        AnalysisAccessRecorder.Recording recording = AnalysisAccessRecorder.start();
        map.getOrDefault(P, BoolImpl.TRUE); // a real read, by the computation itself
        TolerantWrite.setAllowControlledOverwrite(map, P, BoolImpl.TRUE);
        AnalysisAccessRecorder.stop(recording);
        assertNotNull(recording.unusable());
    }

    @Test
    public void off() {
        TolerantWrite.mergedWrites = false;
        assertNotNull(write(map(null), BoolImpl.TRUE, true).unusable());
    }
}
