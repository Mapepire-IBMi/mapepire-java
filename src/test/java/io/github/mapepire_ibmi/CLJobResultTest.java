package io.github.mapepire_ibmi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.github.mapepire_ibmi.types.CLJobResult;

/**
 * Offline checks that CLJobResult derives number, user, and name from job.
 */
class CLJobResultTest {
    @Test
    void constructorDerivesPartsFromJob() {
        CLJobResult result = new CLJobResult("id", true, null, 0, null, 1L, "000123/USER/JOBNAME");

        assertEquals("000123/USER/JOBNAME", result.getJob());
        assertEquals("000123", result.getNumber());
        assertEquals("USER", result.getUser());
        assertEquals("JOBNAME", result.getName());
    }

    @Test
    void jacksonDeserializeDerivesPartsFromJob() throws Exception {
        CLJobResult result = new ObjectMapper().readValue(
                "{\"id\":\"id\",\"success\":true,\"job\":\"000123/USER/JOBNAME\"}",
                CLJobResult.class);

        assertEquals("000123", result.getNumber());
        assertEquals("USER", result.getUser());
        assertEquals("JOBNAME", result.getName());
    }

    @Test
    void setJobUpdatesDerivedParts() {
        CLJobResult result = new CLJobResult();
        result.setJob("000123/USER/JOBNAME");
        result.setJob("000999/OTHER/OTHERJOB");

        assertEquals("000999", result.getNumber());
        assertEquals("OTHER", result.getUser());
        assertEquals("OTHERJOB", result.getName());
    }

    @Test
    void emptyOrMalformedJobLeavesPartsNull() {
        CLJobResult empty = new CLJobResult("id", true, null, 0, null, 1L, "");
        CLJobResult malformed = new CLJobResult("id", true, null, 0, null, 1L, "000123/USER");

        assertNull(empty.getNumber());
        assertNull(empty.getUser());
        assertNull(empty.getName());
        assertNull(malformed.getNumber());
        assertNull(malformed.getUser());
        assertNull(malformed.getName());
    }

    @Test
    void serializationOmitsDerivedParts() throws Exception {
        CLJobResult result = new CLJobResult("id", true, null, 0, null, 1L, "000123/USER/JOBNAME");
        String json = new ObjectMapper().writeValueAsString(result);

        assertFalse(json.contains("\"number\""));
        assertFalse(json.contains("\"user\""));
        assertFalse(json.contains("\"name\""));
    }
}
