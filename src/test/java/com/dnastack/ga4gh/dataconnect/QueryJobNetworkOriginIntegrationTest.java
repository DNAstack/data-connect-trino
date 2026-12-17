package com.dnastack.ga4gh.dataconnect;

import com.dnastack.ga4gh.dataconnect.adapter.trino.TrinoClient;
import com.dnastack.ga4gh.dataconnect.adapter.trino.TrinoDataPage;
import com.dnastack.ga4gh.dataconnect.tenancy.TenantMirrorLifecycleHandler;
import com.dnastack.tenancy.lifecycle.model.TenantSnapshot;
import com.dnastack.tenancy.lifecycle.model.TenantStatus;
import io.zonky.test.db.AutoConfigureEmbeddedDatabase;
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

import java.util.UUID;

import static io.zonky.test.db.AutoConfigureEmbeddedDatabase.DatabaseProvider.EMBEDDED;
import static io.zonky.test.db.AutoConfigureEmbeddedDatabase.RefreshMode.AFTER_EACH_TEST_METHOD;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * A query started from a private network is served, page by page, only to that network: the network is stored with the
 * query job when the query starts and read back for each later request.
 */
@AutoConfigureEmbeddedDatabase(provider = EMBEDDED, refresh = AFTER_EACH_TEST_METHOD, type = AutoConfigureEmbeddedDatabase.DatabaseType.POSTGRES)
@RunWith(SpringJUnit4ClassRunner.class)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        classes = DataConnectTrinoApplication.class,
        properties = {
                "management.tracing.enabled=false",
                "tenant-lifecycle.enabled=false",
                // Table data would otherwise ask these services, through a Wallet token, for the table's data model.
                "app.collection-service.enabled=false",
                "app.indexing-service.enabled=false"
        }
)
@AutoConfigureMockMvc
@ActiveProfiles("no-auth")
public class QueryJobNetworkOriginIntegrationTest {

    private static final String QUERY_ID = "20260916_120000_00001_abcde";

    /** A later page of {@link #QUERY_ID}, as a caller relays it back. */
    private static final String PAGE = "v1/statement/executing/" + QUERY_ID + "/y5bb5cace5500a2cf109b1c50c648b009c40a142f/2";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private TenantMirrorLifecycleHandler lifecycleHandler;

    @MockitoBean
    private TrinoClient trinoClient;

    @Before
    public void stubTrino() {
        // The first page names a next page, so the query is still running when the search returns.
        when(trinoClient.query(anyString(), anyMap()))
                .thenReturn(new TrinoDataPage(QUERY_ID, null, "http://trino.example.com/" + PAGE, null, null, null, null));
        when(trinoClient.next(anyString(), anyMap()))
                .thenReturn(new TrinoDataPage(QUERY_ID, null, null, null, null, null, null));
        when(trinoClient.cancelQuery(anyString(), anyMap())).thenReturn(204);
    }

    private void startQueryFrom(String networkOrigin) throws Exception {
        mockMvc.perform(post("/search")
                        .header("DNAstack-Network-Origin", networkOrigin)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\": \"SELECT 1\"}"))
                .andExpect(status().isOk());
    }

    @Test
    public void getNextPage_should_returnNotFound_when_theRequestComesFromAnotherNetwork() throws Exception {
        startQueryFrom("tre-1");

        mockMvc.perform(get("/search/" + PAGE).param("queryJobId", QUERY_ID).header("DNAstack-Network-Origin", "public"))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/search/" + PAGE).param("queryJobId", QUERY_ID).header("DNAstack-Network-Origin", "tre-2"))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/search/" + PAGE).param("queryJobId", QUERY_ID).header("DNAstack-Network-Origin", "tre-1"))
                .andExpect(status().isOk());
    }

    @Test
    public void deleteQueryJob_should_returnNotFound_when_theRequestComesFromAnotherNetwork() throws Exception {
        startQueryFrom("tre-1");

        mockMvc.perform(delete("/search/" + PAGE).param("queryJobId", QUERY_ID).header("DNAstack-Network-Origin", "public"))
                .andExpect(status().isNotFound());

        verify(trinoClient, never()).cancelQuery(anyString(), anyMap());
    }

    @Test
    public void getNextPage_should_serveAnyNetwork_when_theQueryStartedFromThePublicInternet() throws Exception {
        startQueryFrom("public");

        mockMvc.perform(get("/search/" + PAGE).param("queryJobId", QUERY_ID).header("DNAstack-Network-Origin", "tre-1"))
                .andExpect(status().isOk());
    }

    @Test
    public void getNextPage_should_returnNotFound_when_aTableDataQueryIsReadFromAnotherNetwork() throws Exception {
        mockMvc.perform(get("/table/catalog.schema.samples/data").header("DNAstack-Network-Origin", "tre-1"))
                .andExpect(status().isOk());

        mockMvc.perform(get("/search/" + PAGE).param("queryJobId", QUERY_ID).header("DNAstack-Network-Origin", "public"))
                .andExpect(status().isNotFound());
        mockMvc.perform(get("/search/" + PAGE).param("queryJobId", QUERY_ID).header("DNAstack-Network-Origin", "tre-1"))
                .andExpect(status().isOk());
    }

    @Test
    public void getNextPage_should_returnNotFound_when_aTenantsQueryIsReadFromAnotherNetwork() throws Exception {
        UUID tenantId = UUID.randomUUID();
        lifecycleHandler.onTenantEnabled(TenantSnapshot.builder()
                .id(tenantId)
                .name("tenant-" + tenantId)
                .status(TenantStatus.ENABLED)
                .build());
        mockMvc.perform(post("/tenants/" + tenantId + "/search")
                        .header("DNAstack-Network-Origin", "tre-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\": \"SELECT 1\"}"))
                .andExpect(status().isOk());

        mockMvc.perform(get("/tenants/" + tenantId + "/search/" + PAGE).param("queryJobId", QUERY_ID)
                        .header("DNAstack-Network-Origin", "public"))
                .andExpect(status().isNotFound());
        mockMvc.perform(delete("/tenants/" + tenantId + "/search/" + PAGE).param("queryJobId", QUERY_ID)
                        .header("DNAstack-Network-Origin", "tre-2"))
                .andExpect(status().isNotFound());
        verify(trinoClient, never()).cancelQuery(anyString(), anyMap());
        mockMvc.perform(get("/tenants/" + tenantId + "/search/" + PAGE).param("queryJobId", QUERY_ID)
                        .header("DNAstack-Network-Origin", "tre-1"))
                .andExpect(status().isOk());
    }

    @Test
    public void search_should_returnBadRequest_when_theNetworkOriginHeaderIsMalformed() throws Exception {
        mockMvc.perform(post("/search")
                        .header("DNAstack-Network-Origin", "tre-1,tre-2")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\": \"SELECT 1\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.errors[0].title").value("The DNAstack-Network-Origin header must be public or a private network id"));

        verify(trinoClient, never()).query(anyString(), anyMap());
    }

    @Test
    public void getNextPage_should_returnBadRequest_when_theNetworkOriginHeaderIsMalformed() throws Exception {
        startQueryFrom("tre-1");

        mockMvc.perform(get("/search/" + PAGE).param("queryJobId", QUERY_ID).header("DNAstack-Network-Origin", "TRE-1"))
                .andExpect(status().isBadRequest());
    }
}
