package io.github.mapepire_ibmi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.github.mapepire_ibmi.types.VersionCheckResult;

class VersionCheckResultTest {
    @Test
    void deserializesBuildDateFromSnakeCase() throws Exception {
        ObjectMapper objectMapper = SingletonObjectMapper.getInstance();
        String json = "{"
                + "\"id\":\"req-1\","
                + "\"success\":true,"
                + "\"build_date\":\"2024-01-15\","
                + "\"version\":\"1.2.3\""
                + "}";

        VersionCheckResult result = objectMapper.readValue(json, VersionCheckResult.class);

        assertTrue(result.getSuccess());
        assertEquals("2024-01-15", result.getBuildDate());
        assertEquals("1.2.3", result.getVersion());
    }
}
