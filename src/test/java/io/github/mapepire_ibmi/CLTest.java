package io.github.mapepire_ibmi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrowsExactly;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import java.sql.SQLException;
import java.util.concurrent.ExecutionException;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import io.github.mapepire_ibmi.types.CLCommandResult;
import io.github.mapepire_ibmi.types.CLJobResult;
import io.github.mapepire_ibmi.types.GetClDocResult;
import io.github.mapepire_ibmi.types.GetCmdXmlResult;
import io.github.mapepire_ibmi.types.SqlCLCommandResult;

@Tag("integration")
class CLTest extends MapepireTest {
    private static final String GET_CL_DOC_UNSUPPORTED = "Unknown request type: getcldoc";
    private static final String GET_RCCL_JOB_UNSUPPORTED = "Unknown request type: getrccljob";
    private static final String GET_CMD_XML_UNSUPPORTED = "Unknown request type: getcmdxml";
    private static final String RCCL_UNSUPPORTED = "Unknown request type: rccl";

    @Test
    void validCLCommand() throws Exception {
        SqlJob job = new SqlJob();
        job.connect(MapepireTest.getCreds()).get();

        CLCommandResult resultCl = job.rcclCommand("CHKOBJ OBJ(QSYS) OBJTYPE(*LIB)").get();
        SqlCLCommandResult resultSql = job.clCommand("CHKOBJ OBJ(QSYS) OBJTYPE(*LIB)").get();
        job.close();

        assertClCommandSucceeded(resultSql);
        assumeRcclSupported(resultCl);
        assertClCommandSucceeded(resultCl);
    }

    @Test
    void invalidCLCommand() throws Exception {
        SqlJob job = new SqlJob();
        job.connect(MapepireTest.getCreds()).get();

        CLCommandResult resultCl = job.rcclCommand("SNDMSG").get();
        SqlCLCommandResult resultSql = job.clCommand("SNDMSG").get();
        job.close();

        assumeClMessagesSupported(resultSql);
        assertInvalidClCommand(resultSql);
        assertEquals(-443, resultSql.getSqlRc());
        assertEquals("38501", resultSql.getSqlState());
        assumeRcclSupported(resultCl);
        assertInvalidClCommand(resultCl);
    }

    @Test
    void getRcclJobAfterRemoteCommand() throws Exception {
        SqlJob job = new SqlJob();
        try {
            job.connect(MapepireTest.getCreds()).get();

            CLCommandResult rcclResult = job.rcclCommand("CHKOBJ OBJ(QSYS) OBJTYPE(*LIB)").get();
            assumeRcclSupported(rcclResult);
            assertClCommandSucceeded(rcclResult);

            CLJobResult result;
            try {
                result = job.getRcclJob().get();
            } catch (ExecutionException e) {
                assumeGetRcclJobSupported(e.getCause());
                throw e;
            }

            assertTrue(result.getSuccess());
            assertNotNull(result.getJob());
            assertFalse(result.getJob().isEmpty());

            String[] parts = result.getJob().split("/", 3);
            assertEquals(3, parts.length);
            assertEquals(parts[0], result.getNumber());
            assertEquals(parts[1], result.getUser());
            assertEquals(parts[2], result.getName());
        } finally {
            job.close();
        }
    }

    @Test
    void validCLCommandDocumentation() throws Exception {
        SqlJob job = new SqlJob();
        job.connect(MapepireTest.getCreds()).get();

        GetClDocResult result;
        try {
            result = job.getClDoc("/QSYS.LIB/CRTLIB.CMD").get();
        } catch (ExecutionException e) {
            assumeGetClDocSupported(e.getCause());
            throw e;
        } finally {
            job.close();
        }

        assertTrue(result.getSuccess());
        assertTrue(result.getHtml().contains("<title>Create Library  (CRTLIB)</title>"));
        assertTrue(result.getUim().contains("Help for command CRTLIB"));
    }

    @Test
    void invalidCLCommandDocumentation() throws Exception {
        SqlJob job = new SqlJob();
        job.connect(MapepireTest.getCreds()).get();

        SQLException e = assertThrowsExactly(SQLException.class, () -> {
            try {
                job.getClDoc("/QSYS.LIB/INVALID.CMD").get();
            } catch (Exception ex) {
                throw ex.getCause();
            } finally {
                job.close();
            }
        });
        assumeGetClDocSupported(e);

        assertTrue(e.getMessage()
                .contains("CPF9801 Object INVALID in library QSYS not found."));
    }

    @Test
    void validCLCommandDefinitionXml() throws Exception {
        SqlJob job = new SqlJob();
        job.connect(MapepireTest.getCreds()).get();

        GetCmdXmlResult result;
        try {
            result = job.getCmdXml("/QSYS.LIB/CRTLIB.CMD").get();
        } catch (ExecutionException e) {
            assumeGetCmdXmlSupported(e.getCause());
            throw e;
        } finally {
            job.close();
        }

        assertTrue(result.getSuccess());
        assertNotNull(result.getXml());
        assertFalse(result.getXml().isEmpty());
        assertTrue(result.getXml().contains("CRTLIB"));
    }

    @Test
    void invalidCLCommandDefinitionXml() throws Exception {
        SqlJob job = new SqlJob();
        job.connect(MapepireTest.getCreds()).get();

        SQLException e = assertThrowsExactly(SQLException.class, () -> {
            try {
                job.getCmdXml("/QSYS.LIB/INVALID.CMD").get();
            } catch (Exception ex) {
                throw ex.getCause();
            } finally {
                job.close();
            }
        });
        assumeGetCmdXmlSupported(e);

        assertTrue(e.getMessage()
                .contains("CPF9801 Object INVALID in library QSYS not found."));
    }

    private static void assertClCommandSucceeded(SqlCLCommandResult result) {
        assertTrue(result.getSuccess());
        assertNotNull(result.getData());
        assertEquals(0, result.getData().size());
    }

    private static void assertInvalidClCommand(SqlCLCommandResult result) {
        assertTrue(result.getData().size() >= 2);
        assertFalse(result.getSuccess());
        assertTrue(result.getData().stream()
                .allMatch(message -> message.getId() != null && message.getId().startsWith("CP")),
                String.valueOf(result.getData().stream().map(message -> message.getId())
                        .reduce((left, right) -> left + ", " + right).orElse("")));
    }

    private static void assumeRcclSupported(CLCommandResult result) {
        assumeFalse(result.getError() != null && result.getError().contains(RCCL_UNSUPPORTED),
                "Server does not support rccl");
    }

    private static void assumeClMessagesSupported(SqlCLCommandResult result) {
        boolean legacyMessages = result.getData() != null
                && result.getData().stream().anyMatch(message -> message.getId() == null);
        assumeFalse(legacyMessages, "Server does not return the current CL message format");
    }

    private static void assumeGetClDocSupported(Throwable error) {
        assumeFalse(error instanceof SQLException && error.getMessage() != null
                && error.getMessage().contains(GET_CL_DOC_UNSUPPORTED),
                "Server does not support getcldoc");
    }

    private static void assumeGetRcclJobSupported(Throwable error) {
        assumeFalse(error instanceof SQLException && error.getMessage() != null
                && error.getMessage().contains(GET_RCCL_JOB_UNSUPPORTED),
                "Server does not support getrccljob");
    }

    private static void assumeGetCmdXmlSupported(Throwable error) {
        assumeFalse(error instanceof SQLException && error.getMessage() != null
                && error.getMessage().contains(GET_CMD_XML_UNSUPPORTED),
                "Server does not support getcmdxml");
    }
}
