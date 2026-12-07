package com.airesume.server.util;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AiInputCompressorTest {
    @Test
    void resumeSectionsTakePrecedenceOverSelfEvaluationTruncation() {
        String line = "专业技能与自我评价" + "细节".repeat(80);
        assertEquals(line + "\n", AiInputCompressor.compressResume(line, 1000));
        assertEquals(TokenEstimator.safeTruncate(line + "\n", 20), AiInputCompressor.compressResume(line, 20));
        String selfEvaluation = "自我评价" + "细节".repeat(80);
        assertEquals(selfEvaluation.substring(0, 100) + "...\n", AiInputCompressor.compressResume(selfEvaluation, 1000));
    }
}
