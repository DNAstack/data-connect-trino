package com.dnastack.ga4gh.dataconnect;

import com.dnastack.ga4gh.dataconnect.adapter.trino.TrinoClient;
import com.dnastack.ga4gh.dataconnect.adapter.trino.TrinoDataPage;
import com.dnastack.ga4gh.dataconnect.adapter.trino.exception.TrinoUnexpectedHttpResponseException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import io.zonky.test.db.AutoConfigureEmbeddedDatabase;
import org.jdbi.v3.core.Jdbi;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.junit4.SpringJUnit4ClassRunner;
import org.springframework.test.web.servlet.MockMvc;

import java.time.Instant;
import java.util.Optional;

import static io.zonky.test.db.AutoConfigureEmbeddedDatabase.DatabaseProvider.EMBEDDED;
import static io.zonky.test.db.AutoConfigureEmbeddedDatabase.RefreshMode.AFTER_EACH_TEST_METHOD;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * A query started by {@code POST /search} is released in Trino when the request fails before the caller receives a
 * page link: with no link, the caller can neither read the query's next page nor cancel it.
 */
@AutoConfigureEmbeddedDatabase(provider = EMBEDDED, refresh = AFTER_EACH_TEST_METHOD, type = AutoConfigureEmbeddedDatabase.DatabaseType.POSTGRES)
@RunWith(SpringJUnit4ClassRunner.class)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        classes = DataConnectTrinoApplication.class,
        properties = {
                "management.tracing.enabled=false",
                "tenant-lifecycle.enabled=false",
                "app.collection-service.enabled=false",
                "app.indexing-service.enabled=false"
        }
)
@AutoConfigureMockMvc
@ActiveProfiles("no-auth")
public class SearchQueryReleaseIntegrationTest {

    private static final String QUERY_ID = "20261229_120000_00001_abcde";

    /** The page Trino names in its answer to the statement, as Trino issues it for a queued query. */
    private static final String QUEUED_PAGE = "v1/statement/queued/" + QUERY_ID + "/y0ad402fbb8805442dcf0df3f85ef6f213f5ea446/1";

    /** The page after {@link #QUEUED_PAGE}. */
    private static final String EXECUTING_PAGE = "v1/statement/executing/" + QUERY_ID + "/y5bb5cace5500a2cf109b1c50c648b009c40a142f/1";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private Jdbi jdbi;

    @MockitoBean
    private TrinoClient trinoClient;

    @Before
    public void stubTrino() {
        when(trinoClient.query(anyString(), anyMap()))
                .thenReturn(new TrinoDataPage(QUERY_ID, null, "http://trino.example.com/" + QUEUED_PAGE, null, null, null, null));
        when(trinoClient.cancelQuery(anyString(), anyMap())).thenReturn(204);
    }

    private void search() throws Exception {
        mockMvc.perform(post("/search")
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"query\": \"SELECT 1\"}"));
    }

    private Optional<Instant> storedFinishTime() {
        return jdbi.withHandle(handle -> handle.createQuery("SELECT finished_at FROM query_job WHERE id = :id")
                .bind("id", QUERY_ID)
                .mapTo(Instant.class)
                .findOne());
    }

    @Test
    public void search_should_cancelTheTrinoQuery_when_trinoFailsToAnswerTheNextPage() throws Exception {
        when(trinoClient.next(eq(QUEUED_PAGE), anyMap()))
                .thenThrow(new TrinoUnexpectedHttpResponseException(500, "Error in query execution"));

        search();

        verify(trinoClient).cancelQuery(eq(QUEUED_PAGE), anyMap());
    }

    @Test
    public void search_should_finishTheQueryJob_when_trinoFailsToAnswerTheNextPage() throws Exception {
        when(trinoClient.next(eq(QUEUED_PAGE), anyMap()))
                .thenThrow(new TrinoUnexpectedHttpResponseException(500, "Error in query execution"));

        search();

        assertThat(storedFinishTime()).as("finish time of the query job").isPresent();
    }

    @Test
    public void search_shouldNot_cancelTheTrinoQuery_when_theCallerReceivesALinkToTheNextPage() throws Exception {
        ArrayNode columns = new ObjectMapper().createArrayNode();
        columns.addObject().put("name", "col1").putObject("typeSignature").put("rawType", "integer");
        ArrayNode rows = new ObjectMapper().createArrayNode();
        rows.addArray().add(1);
        when(trinoClient.next(eq(QUEUED_PAGE), anyMap()))
                .thenReturn(new TrinoDataPage(QUERY_ID, null, "http://trino.example.com/" + EXECUTING_PAGE, null, columns, rows, null));

        mockMvc.perform(post("/search")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\": \"SELECT 1\"}"))
                .andExpect(status().isOk());

        verify(trinoClient, never()).cancelQuery(anyString(), anyMap());
    }
}
