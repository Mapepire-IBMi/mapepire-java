package io.github.mapepire_ibmi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrowsExactly;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import io.github.mapepire_ibmi.types.QueryOptions;
import io.github.mapepire_ibmi.types.exceptions.ClientException;

/**
 * Offline tests for {@link Query#addToBatch}. These do not require a Mapepire
 * server.
 */
@Timeout(10)
class QueryBatchTest {
    private static final String NOT_2D = "Parameter 'parameters' must be a 2D list of parameters to the query";

    private static final String SQL = "INSERT INTO T (ID, NAME) VALUES (?, ?)";

    @Test
    @SuppressWarnings({ "rawtypes", "unchecked" })
    void addToBatchRejectsFlatParameters() {
        Query query = new SqlJob().query(SQL);
        List flat = Arrays.asList(1, 2);

        ClientException e = assertThrowsExactly(ClientException.class, () -> query.addToBatch(flat));
        assertEquals(NOT_2D, e.getMessage());
    }

    @Test
    void addToBatchRejectsExistingFlatParameters() {
        ArrayList<Object> flat = new ArrayList<>(Arrays.asList(1, "A"));
        Query query = new SqlJob().query(SQL, new QueryOptions(false, flat));

        ClientException e = assertThrowsExactly(ClientException.class,
                () -> query.addToBatch(Arrays.asList(Arrays.asList(2, "B"))));

        assertEquals(NOT_2D, e.getMessage());
        assertEquals(Arrays.asList(1, "A"), flat);
    }

    @Test
    void addToBatchCopiesExistingParameters() throws Exception {
        ArrayList<Object> rows = new ArrayList<>();
        rows.add(Arrays.asList(1, "A"));
        Query query = new SqlJob().query(SQL, new QueryOptions(false, rows));

        List<?> first = query.addToBatch(Arrays.asList(Arrays.asList(2, "B")));
        List<?> second = query.addToBatch(Arrays.asList(Arrays.asList(3, "C")));

        assertEquals(1, rows.size());
        assertEquals(Arrays.asList(1, "A"), rows.get(0));
        assertEquals(Arrays.asList(Arrays.asList(1, "A"), Arrays.asList(2, "B")), first);
        assertEquals(Arrays.asList(
                Arrays.asList(1, "A"),
                Arrays.asList(2, "B"),
                Arrays.asList(3, "C")), second);
    }
}
