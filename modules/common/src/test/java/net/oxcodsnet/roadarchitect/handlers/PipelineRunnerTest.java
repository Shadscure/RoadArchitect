package net.oxcodsnet.roadarchitect.handlers;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class PipelineRunnerTest {

    @Test
    void allowsChunkLoads_onlyForInitMode() {
        assertTrue(PipelineRunner.allowsChunkLoads(PipelineRunner.PipelineMode.INIT));
        assertFalse(PipelineRunner.allowsChunkLoads(PipelineRunner.PipelineMode.CHUNK));
        assertFalse(PipelineRunner.allowsChunkLoads(PipelineRunner.PipelineMode.PERIODIC));
    }
}
