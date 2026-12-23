package com.dnastack.ga4gh.dataconnect.adapter.trino;

import com.dnastack.ga4gh.dataconnect.ApplicationConfig;
import com.dnastack.ga4gh.dataconnect.DataModelSupplier;
import com.dnastack.ga4gh.dataconnect.adapter.trino.exception.InvalidQueryJobException;
import com.dnastack.ga4gh.dataconnect.adapter.trino.exception.QueryParsingException;
import com.dnastack.ga4gh.dataconnect.adapter.trino.exception.TrinoBadlyQualifiedNameException;
import com.dnastack.ga4gh.dataconnect.adapter.trino.exception.TrinoInternalErrorException;
import com.dnastack.ga4gh.dataconnect.adapter.trino.exception.TrinoNoSuchCatalogException;
import com.dnastack.ga4gh.dataconnect.adapter.trino.exception.TrinoUnknownTenantException;
import com.dnastack.ga4gh.dataconnect.adapter.trino.exception.TrinoUserUnauthorizedException;
import com.dnastack.ga4gh.dataconnect.model.NetworkOrigin;
import com.dnastack.ga4gh.dataconnect.model.DataModel;
import com.dnastack.ga4gh.dataconnect.model.TableData;
import com.dnastack.ga4gh.dataconnect.model.TablesList;
import com.dnastack.ga4gh.dataconnect.repository.QueryJob;
import com.dnastack.ga4gh.dataconnect.repository.QueryJobDao;
import com.dnastack.tenancy.context.TenantContextAccessor;
import com.dnastack.tenancy.context.TenantId;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.micrometer.tracing.CurrentTraceContext;
import io.micrometer.tracing.TraceContext;
import io.micrometer.tracing.Tracer;
import lombok.extern.slf4j.Slf4j;
import org.hamcrest.Matchers;
import org.jdbi.v3.core.Jdbi;
import org.jdbi.v3.core.extension.ExtensionCallback;
import org.jdbi.v3.core.extension.ExtensionConsumer;
import org.junit.Before;
import org.junit.Test;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.UncheckedIOException;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.hamcrest.collection.IsMapContaining.hasEntry;
import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@Slf4j
public class TrinoDataConnectAdapterTest {

    private static final ObjectMapper objectMapper = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    private Tracer tracer;

    /**
     * The object under test
     */
    TrinoDataConnectAdapter dataConnectAdapter;

    /**
     * The data model that will always be returned by the DataModelSupplier. Tests can modify this before calling
     * into dataConnectAdapter.
     */
    DataModel fakeDataModel;

    /**
     * The source of Trino responses. Tests should load it with Trino response data using
     * mockTrinoClient.setResponsePages().
     */
    MockTrinoClient mockTrinoClient = new MockTrinoClient();

    /**
     * Managed by the mock QueryJobDao:
     * Set when create(any) is called; returned when get(any) is called.
     */
    QueryJob currentQueryJob;

    static class MockTrinoClient implements TrinoClient {

        private Iterator<String> responsePageIterator;

        /**
         * The cancelQuery() mock returns this status (default NO_CONTENT means success). Tests may alter this value
         * to simulate failure or rejection.
         */
        int cancelQueryStatus = HttpStatus.NO_CONTENT.value();

        /** The pages cancelQuery was asked to cancel, in call order. */
        final List<String> cancelledPages = new ArrayList<>();

        /** When set, cancelQuery records the page and then throws this, to simulate Trino being unreachable. */
        RuntimeException cancelFailure;

        void setResponsePages(List<String> responsePages) {
            responsePageIterator = responsePages.iterator();
        }

        @Override
        public TrinoDataPage query(String statement, Map<String, String> extraCredentials) {
            return next("first", extraCredentials);
        }

        @Override
        public TrinoDataPage next(String page, Map<String, String> extraCredentials) {
            if (responsePageIterator == null) {
                throw new IllegalStateException("You need to set up some Trino responses by calling setResponsePages()");
            }
            try {
                return objectMapper.readValue(responsePageIterator.next(), TrinoDataPage.class);
            } catch (JsonProcessingException e) {
                throw new UncheckedIOException(e);
            }
        }

        @Override
        public int cancelQuery(String page, Map<String, String> extraCredentials) {
            log.info("Something called MockTrinoClient.cancelQuery({})", page);
            cancelledPages.add(page);
            if (cancelFailure != null) {
                throw cancelFailure;
            }
            return cancelQueryStatus;
        }
    }

    private ApplicationConfig mockApplicationConfig;

    private QueryJobDao queryJobDao;

    private final TenantContextAccessor tenantContextAccessor = new TenantContextAccessor();

    @Before
    public void setUp() {
        // Minimal Tracer stub: only currentTraceContext().context().traceId() is exercised
        // by the code under test (when persisting QueryJob.originalTraceId).
        TraceContext traceContext = mock(TraceContext.class);
        when(traceContext.traceId()).thenReturn("00000000000000000000000000000000");
        CurrentTraceContext currentTraceContext = mock(CurrentTraceContext.class);
        when(currentTraceContext.context()).thenReturn(traceContext);
        tracer = mock(Tracer.class);
        when(tracer.currentTraceContext()).thenReturn(currentTraceContext);

        // mock QueryJobDao and JDBI
        queryJobDao = mock(QueryJobDao.class);
        doAnswer(invocation -> {
            currentQueryJob = invocation.getArgument(0);
            return currentQueryJob;
        }).when(queryJobDao).create(any(QueryJob.class));
        when(queryJobDao.get(any(), any())).thenAnswer(invocation -> Optional.ofNullable(currentQueryJob));

        Jdbi jdbi = mock(Jdbi.class);
        doAnswer(invocation -> {
            ExtensionConsumer extensionConsumer = invocation.getArgument(1);
            extensionConsumer.useExtension(queryJobDao);
            return null;
        }).when(jdbi).useExtension(eq(QueryJobDao.class), any());
        doAnswer(invocation -> {
            ExtensionCallback extensionCallback = invocation.getArgument(1);
            return extensionCallback.withExtension(queryJobDao);
        }).when(jdbi).withExtension(eq(QueryJobDao.class), any());

        fakeDataModel = new DataModel(
                URI.create("https://exaple.com/test-data-model"),
                "Test data model",
                null,
                Map.of(),
                null);
        DataModelSupplier dataModelSupplier = (tenantId, tableName) -> fakeDataModel;

        mockApplicationConfig = mock(ApplicationConfig.class);
        when(mockApplicationConfig.getHiddenCatalogs()).thenReturn(Collections.emptySet()); // Default: no hidden catalogs

        dataConnectAdapter = new TrinoDataConnectAdapter(
                mockTrinoClient, jdbi, mockApplicationConfig, List.of(dataModelSupplier), tracer,
                tenantContextAccessor, Duration.ofMinutes(5), 100
        );
    }

    private MockHttpServletRequest createRequestWithForwardedHeaders() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("X-Forwarded-Proto", "http");
        request.addHeader("X-Forwarded-Host", "test.host");
        request.addHeader("X-Forwarded-Port", "1234");
        request.addHeader("X-Forwarded-Prefix", "/testprefix");
        request.setContextPath(""); // Important for ServletUriComponentsBuilder fallback
        return request;
    }

    private String getExpectedBaseUrl() {
        return "http://test.host:1234/testprefix";
    }

    /**
     * A page as a caller relays it back: the path of a Trino statement URI, minus this service's
     * "/search/" prefix. The trailing segment is the pagination token, and the one before it the slug
     * Trino issued for that token.
     */
    private static final String RELAYED_PAGE =
            "v1/statement/executing/20260902_203359_48519_fnmag/y5bb5cace5500a2cf109b1c50c648b009c40a142f/4";

    @Test
    public void deleteQueryJob_should_markTheJobFinished_when_trinoAcceptsThePage() {
        currentQueryJob = QueryJob.builder().id("20260902_203359_48519_fnmag").build();
        mockTrinoClient.cancelQueryStatus = HttpStatus.NO_CONTENT.value();

        dataConnectAdapter.deleteQueryJob(RELAYED_PAGE, currentQueryJob.getId(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of());

        assertThat("the page the caller offered is the one relayed to Trino",
                mockTrinoClient.cancelledPages, Matchers.contains(RELAYED_PAGE));
        verify(queryJobDao).setQueryFinishedAndLastActivityTime(TenantId.MANAGEMENT, currentQueryJob.getId());
    }

    @Test
    public void deleteQueryJob_shouldNot_markTheJobFinished_when_trinoRejectsThePage() {
        currentQueryJob = QueryJob.builder().id("20260902_203359_48519_fnmag").build();
        // Trino issues each page under a slug of its own and 404s a page it did not issue, which is what a
        // caller holding nothing but a guessed query job id can offer.
        mockTrinoClient.cancelQueryStatus = HttpStatus.NOT_FOUND.value();

        try {
            dataConnectAdapter.deleteQueryJob(RELAYED_PAGE, currentQueryJob.getId(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of());
            fail("Expected a rejected page to fail the cancellation");
        } catch (InvalidQueryJobException expected) {
            assertThat(expected.getQueryJobId(), equalTo(currentQueryJob.getId()));
        }

        verify(queryJobDao, never()).setQueryFinishedAndLastActivityTime(any(), any());
    }

    @Test
    public void deleteQueryJob_shouldNot_askTrinoToCancel_when_thePageNamesAnotherQuery() {
        currentQueryJob = QueryJob.builder().id("20260902_203359_48519_fnmag").build();
        String pageOfAnotherQuery =
                "v1/statement/executing/20260902_074525_06412_fnmag/yb4d5fc239db718acc29d20a1d38d6522143ae656/6";

        try {
            dataConnectAdapter.deleteQueryJob(pageOfAnotherQuery, currentQueryJob.getId(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of());
            fail("Expected a page belonging to another query to fail the cancellation");
        } catch (InvalidQueryJobException expected) {
            assertThat(expected.getQueryJobId(), equalTo(currentQueryJob.getId()));
        }

        assertThat("Trino is not asked to cancel a page that names another query",
                mockTrinoClient.cancelledPages, Matchers.empty());
        verify(queryJobDao, never()).setQueryFinishedAndLastActivityTime(any(), any());
    }

    @Test
    public void deleteQueryJob_shouldNot_askTrinoToCancel_when_thePageIsTheManagementApiPath() {
        currentQueryJob = QueryJob.builder().id("20260902_203359_48519_fnmag").build();
        // Trino's management path cancels a query from its id alone, with no per-page slug. Its id segment matches, so
        // a bare substring check would relay it; but it is not a page Trino issued for this query, so it is refused.
        String managementPath = "v1/query/" + currentQueryJob.getId();

        try {
            dataConnectAdapter.deleteQueryJob(managementPath, currentQueryJob.getId(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of());
            fail("Expected the Trino management path to fail the cancellation");
        } catch (InvalidQueryJobException expected) {
            assertThat(expected.getQueryJobId(), equalTo(currentQueryJob.getId()));
        }

        assertThat("Trino is not asked to cancel via its management path",
                mockTrinoClient.cancelledPages, Matchers.empty());
        verify(queryJobDao, never()).setQueryFinishedAndLastActivityTime(any(), any());
    }


    @Test
    public void deleteQueryJob_shouldNot_askTrinoToCancel_when_noPageIsNamed() {
        currentQueryJob = QueryJob.builder().id("20260902_203359_48519_fnmag").build();

        try {
            dataConnectAdapter.deleteQueryJob("", currentQueryJob.getId(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of());
            fail("Expected a cancellation naming no page to fail");
        } catch (InvalidQueryJobException expected) {
            assertThat(expected.getQueryJobId(), equalTo(currentQueryJob.getId()));
        }

        assertThat(mockTrinoClient.cancelledPages, Matchers.empty());
        verify(queryJobDao, never()).setQueryFinishedAndLastActivityTime(any(), any());
    }

    @Test
    public void deleteQueryJob_shouldNot_askTrinoToCancel_when_theQueryJobIsUnknown() {
        currentQueryJob = null;

        try {
            dataConnectAdapter.deleteQueryJob(RELAYED_PAGE, "20260902_000000_00001_fnmag", NetworkOrigin.NO_PRIVATE_NETWORK, Map.of());
            fail("Expected an unknown query job to fail the cancellation");
        } catch (InvalidQueryJobException expected) {
            assertThat(expected.getQueryJobId(), equalTo("20260902_000000_00001_fnmag"));
        }

        assertThat(mockTrinoClient.cancelledPages, Matchers.empty());
    }

    @Test
    public void getNextSearchPage_shouldNot_askTrinoForThePage_when_thePageNamesAnotherQuery() {
        currentQueryJob = QueryJob.builder().id("20260902_203359_48519_fnmag").build();
        String pageOfAnotherQuery =
                "v1/statement/executing/20260902_074525_06412_fnmag/yb4d5fc239db718acc29d20a1d38d6522143ae656/6";

        // mockTrinoClient.setResponsePages() is deliberately not called: if Trino were asked for the page, the mock
        // would throw IllegalStateException instead of InvalidQueryJobException, failing this test for the right
        // reason to show a page validation bypass.
        try {
            dataConnectAdapter.getNextSearchPage(pageOfAnotherQuery, currentQueryJob.getId(), new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of());
            fail("Expected a page belonging to another query to be rejected");
        } catch (InvalidQueryJobException expected) {
            assertThat(expected.getQueryJobId(), equalTo(currentQueryJob.getId()));
        }
    }

    private static final NetworkOrigin TRE_1 = new NetworkOrigin.PrivateNetwork("tre-1");

    /** One page of a query whose results Trino has finished sending. */
    private static final String LAST_PAGE = """
            {"id": "20260902_203359_48519_fnmag", "columns": [], "data": []}
            """;

    @Test
    public void search_should_recordThePrivateNetwork_when_theQueryStartsFromOne() {
        mockTrinoClient.setResponsePages(List.of(LAST_PAGE));

        dataConnectAdapter.search("SELECT 1", new MockHttpServletRequest(), TRE_1, Map.of(), null);

        assertThat(currentQueryJob.getNetworkOrigin(), equalTo("tre-1"));
    }

    @Test
    public void search_should_recordNoNetwork_when_theQueryStartsFromNoPrivateNetwork() {
        mockTrinoClient.setResponsePages(List.of(LAST_PAGE));

        dataConnectAdapter.search("SELECT 1", new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of(), null);

        assertThat(currentQueryJob.getNetworkOrigin(), nullValue());
    }

    @Test
    public void getNextSearchPage_shouldNot_askTrinoForThePage_when_theRequestComesFromAnotherNetwork() {
        currentQueryJob = QueryJob.builder().id("20260902_203359_48519_fnmag").networkOrigin("tre-1").build();

        // No Trino responses are set up: asking Trino for the page would throw IllegalStateException.
        for (NetworkOrigin origin : List.of(NetworkOrigin.NO_PRIVATE_NETWORK, new NetworkOrigin.PrivateNetwork("tre-2"))) {
            try {
                dataConnectAdapter.getNextSearchPage(RELAYED_PAGE, currentQueryJob.getId(), new MockHttpServletRequest(), origin, Map.of());
                fail("Expected a page request from " + origin + " to be refused");
            } catch (InvalidQueryJobException expected) {
                assertThat(expected.getQueryJobId(), equalTo(currentQueryJob.getId()));
            }
        }
        verify(queryJobDao, never()).setLastActivityAt(any(), any(), any());
    }

    @Test
    public void getNextSearchPage_should_returnThePage_when_theRequestComesFromTheNetworkTheQueryStartedFrom() {
        currentQueryJob = QueryJob.builder().id("20260902_203359_48519_fnmag").networkOrigin("tre-1").query("SELECT 1").build();
        mockTrinoClient.setResponsePages(List.of(LAST_PAGE));

        TableData page = dataConnectAdapter.getNextSearchPage(RELAYED_PAGE, currentQueryJob.getId(), new MockHttpServletRequest(), TRE_1, Map.of());

        assertThat(page.getPagination().getNextPageUrl(), nullValue());
    }

    @Test
    public void getNextSearchPage_should_returnThePage_when_theQueryStartedFromNoPrivateNetwork() {
        currentQueryJob = QueryJob.builder().id("20260902_203359_48519_fnmag").query("SELECT 1").build();
        mockTrinoClient.setResponsePages(List.of(LAST_PAGE));

        TableData page = dataConnectAdapter.getNextSearchPage(RELAYED_PAGE, currentQueryJob.getId(), new MockHttpServletRequest(), TRE_1, Map.of());

        assertThat(page.getPagination().getNextPageUrl(), nullValue());
    }

    @Test
    public void deleteQueryJob_shouldNot_askTrinoToCancel_when_theRequestComesFromAnotherNetwork() {
        currentQueryJob = QueryJob.builder().id("20260902_203359_48519_fnmag").networkOrigin("tre-1").build();

        try {
            dataConnectAdapter.deleteQueryJob(RELAYED_PAGE, currentQueryJob.getId(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of());
            fail("Expected a cancellation from another network to be refused");
        } catch (InvalidQueryJobException expected) {
            assertThat(expected.getQueryJobId(), equalTo(currentQueryJob.getId()));
        }

        assertThat(mockTrinoClient.cancelledPages, Matchers.empty());
        verify(queryJobDao, never()).setQueryFinishedAndLastActivityTime(any(), any());
    }

    @Test
    public void deleteQueryJob_should_cancelTheQuery_when_theRequestComesFromTheNetworkTheQueryStartedFrom() {
        currentQueryJob = QueryJob.builder().id("20260902_203359_48519_fnmag").networkOrigin("tre-1").build();

        dataConnectAdapter.deleteQueryJob(RELAYED_PAGE, currentQueryJob.getId(), TRE_1, Map.of());

        assertThat(mockTrinoClient.cancelledPages, Matchers.contains(RELAYED_PAGE));
    }

    private static final String GA4GH_TYPE_QUERY = "SELECT ga4gh_type(col1, '$ref:http://example.com/col1-schema') FROM t";

    /** A statement that is not a SELECT, so finishing its query job clears its stored text. */
    private static final String INSERT_STATEMENT = "INSERT INTO t VALUES ('a')";

    /**
     * Makes the mock QueryJobDao record a query job as finished, as the real statements do. {@code clearsQueryText}
     * says whether they also clear the job's stored query text, as they do for a statement that is not a SELECT.
     */
    private void recordFinish(boolean clearsQueryText) {
        doAnswer(invocation -> {
            currentQueryJob = finished(currentQueryJob, invocation.getArgument(1), clearsQueryText);
            return null;
        }).when(queryJobDao).setFinishedAt(any(), any(), any());
        doAnswer(invocation -> {
            currentQueryJob = finished(currentQueryJob, Instant.now(), clearsQueryText);
            return null;
        }).when(queryJobDao).setQueryFinishedAndLastActivityTime(any(), any());
    }

    private static QueryJob finished(QueryJob queryJob, Instant finishedAt, boolean clearsQueryText) {
        QueryJob finishedJob = queryJob.toBuilder().finishedAt(finishedAt).build();
        return clearsQueryText ? finishedJob.toBuilder().query("").build() : finishedJob;
    }

    /** A results page of query "q1" holding one row; {@code nextPage} is null on the last page. */
    private static String resultsPage(String value, String nextPage) {
        String nextUri = nextPage == null ? "null" : "\"http://trino.example.com/v1/statement/executing/q1/slug/" + nextPage + "\"";
        return """
                {
                    "id": "q1",
                    "nextUri": %s,
                    "columns": [ { "name": "col1", "typeSignature": { "rawType": "varchar" } } ],
                    "data": [ [ "%s" ] ]
                }
                """.formatted(nextUri, value);
    }

    @Test
    public void getNextSearchPage_should_applyGa4ghType_on_everyPageOfAMultiPageQuery() {
        recordFinish(false);
        mockTrinoClient.setResponsePages(List.of(
                """
                    { "id": "q1", "nextUri": "http://trino.example.com/v1/statement/executing/q1/slug/1" }
                """,
                resultsPage("a", "2"),
                resultsPage("b", null)
        ));

        dataConnectAdapter.search(GA4GH_TYPE_QUERY, new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of(), null);
        TableData middlePage = dataConnectAdapter.getNextSearchPage(
                "v1/statement/executing/q1/slug/1", "q1", new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of());
        TableData lastPage = dataConnectAdapter.getNextSearchPage(
                "v1/statement/executing/q1/slug/2", "q1", new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of());

        assertThat("ga4gh_type on a page before the last",
                middlePage.getDataModel().getProperties().get("col1").getRef(), equalTo("http://example.com/col1-schema"));
        assertThat("ga4gh_type on the last page",
                lastPage.getDataModel().getProperties().get("col1").getRef(), equalTo("http://example.com/col1-schema"));
    }

    @Test
    public void getNextSearchPage_should_finishTheQueryJob_when_itServesTheLastPage() {
        recordFinish(false);
        mockTrinoClient.setResponsePages(List.of(
                """
                    { "id": "q1", "nextUri": "http://trino.example.com/v1/statement/executing/q1/slug/1" }
                """,
                resultsPage("a", "2"),
                resultsPage("b", null)
        ));

        dataConnectAdapter.search(GA4GH_TYPE_QUERY, new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of(), null);
        dataConnectAdapter.getNextSearchPage(
                "v1/statement/executing/q1/slug/1", "q1", new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of());
        assertThat("finish time while pages remain", currentQueryJob.getFinishedAt(), nullValue());

        dataConnectAdapter.getNextSearchPage(
                "v1/statement/executing/q1/slug/2", "q1", new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of());
        assertThat("finish time after the last page", currentQueryJob.getFinishedAt(), notNullValue());
    }

    @Test
    public void search_should_finishTheQueryJob_when_theFirstPageIsTheLast() {
        recordFinish(false);
        mockTrinoClient.setResponsePages(List.of(resultsPage("a", null)));

        TableData firstPage = dataConnectAdapter.search(
                GA4GH_TYPE_QUERY, new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of(), null);

        assertThat("ga4gh_type on the only page",
                firstPage.getDataModel().getProperties().get("col1").getRef(), equalTo("http://example.com/col1-schema"));
        assertThat("finish time after the only page", currentQueryJob.getFinishedAt(), notNullValue());
    }

    @Test
    public void search_shouldNot_finishTheQueryJob_when_morePagesFollow() {
        recordFinish(false);
        mockTrinoClient.setResponsePages(List.of(resultsPage("a", "1")));

        dataConnectAdapter.search(GA4GH_TYPE_QUERY, new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of(), null);

        assertThat("finish time while pages remain", currentQueryJob.getFinishedAt(), nullValue());
    }

    /** A ga4gh_type call on a column no page holds, so converting any page with rows fails. */
    private static final String GA4GH_TYPE_ON_MISSING_COLUMN_QUERY =
            "SELECT ga4gh_type(missing, '$ref:http://example.com/missing-schema') FROM t";

    /** The first page of query "q1", queued in Trino with no rows yet. */
    private static final String QUEUED_FIRST_PAGE = """
                { "id": "q1", "nextUri": "http://trino.example.com/v1/statement/executing/q1/slug/1" }
            """;

    @Test
    public void search_should_finishTheQueryJob_when_theOnlyPageCannotBeConverted() {
        recordFinish(false);
        mockTrinoClient.setResponsePages(List.of(resultsPage("a", null)));

        assertThrows(QueryParsingException.class, () -> dataConnectAdapter.search(
                GA4GH_TYPE_ON_MISSING_COLUMN_QUERY, new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of(), null));

        assertThat("finish time after the only page failed", currentQueryJob.getFinishedAt(), notNullValue());
    }

    @Test
    public void search_should_finishTheQueryJob_when_aFirstPageWithMorePagesCannotBeConverted() {
        recordFinish(false);
        mockTrinoClient.setResponsePages(List.of(resultsPage("a", "1")));

        assertThrows(QueryParsingException.class, () -> dataConnectAdapter.search(
                GA4GH_TYPE_ON_MISSING_COLUMN_QUERY, new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of(), null));

        assertThat("finish time after the first page failed", currentQueryJob.getFinishedAt(), notNullValue());
    }

    @Test
    public void search_should_cancelTheTrinoQuery_when_aFirstPageWithMorePagesCannotBeConverted() {
        mockTrinoClient.setResponsePages(List.of(resultsPage("a", "1")));

        assertThrows(QueryParsingException.class, () -> dataConnectAdapter.search(
                GA4GH_TYPE_ON_MISSING_COLUMN_QUERY, new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of(), null));

        assertThat(mockTrinoClient.cancelledPages, Matchers.contains("v1/statement/executing/q1/slug/1"));
    }

    @Test
    public void search_should_keepTheConversionError_when_trinoRefusesTheCancellation() {
        mockTrinoClient.cancelQueryStatus = HttpStatus.INTERNAL_SERVER_ERROR.value();
        mockTrinoClient.setResponsePages(List.of(resultsPage("a", "1")));

        assertThrows(QueryParsingException.class, () -> dataConnectAdapter.search(
                GA4GH_TYPE_ON_MISSING_COLUMN_QUERY, new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of(), null));

        assertThat(mockTrinoClient.cancelledPages, Matchers.contains("v1/statement/executing/q1/slug/1"));
    }

    @Test
    public void search_should_keepTheConversionError_when_trinoCannotBeReachedToCancel() {
        mockTrinoClient.cancelFailure = new IllegalStateException("Trino is unreachable");
        mockTrinoClient.setResponsePages(List.of(resultsPage("a", "1")));

        assertThrows(QueryParsingException.class, () -> dataConnectAdapter.search(
                GA4GH_TYPE_ON_MISSING_COLUMN_QUERY, new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of(), null));

        assertThat(mockTrinoClient.cancelledPages, Matchers.contains("v1/statement/executing/q1/slug/1"));
    }

    @Test
    public void search_shouldNot_cancelTheTrinoQuery_when_theOnlyPageCannotBeConverted() {
        mockTrinoClient.setResponsePages(List.of(resultsPage("a", null)));

        assertThrows(QueryParsingException.class, () -> dataConnectAdapter.search(
                GA4GH_TYPE_ON_MISSING_COLUMN_QUERY, new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of(), null));

        assertThat(mockTrinoClient.cancelledPages, Matchers.empty());
    }

    @Test
    public void search_shouldNot_cancelTheTrinoQuery_when_morePagesFollow() {
        mockTrinoClient.setResponsePages(List.of(resultsPage("a", "1")));

        dataConnectAdapter.search(GA4GH_TYPE_QUERY, new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of(), null);

        assertThat(mockTrinoClient.cancelledPages, Matchers.empty());
    }

    @Test
    public void getNextSearchPage_should_finishTheQueryJob_when_aLaterPageCannotBeConverted() {
        recordFinish(false);
        mockTrinoClient.setResponsePages(List.of(QUEUED_FIRST_PAGE, resultsPage("a", "2")));
        dataConnectAdapter.search(
                GA4GH_TYPE_ON_MISSING_COLUMN_QUERY, new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of(), null);

        assertThrows(QueryParsingException.class, () -> dataConnectAdapter.getNextSearchPage(
                "v1/statement/executing/q1/slug/1", "q1", new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of()));

        assertThat("finish time after a later page failed", currentQueryJob.getFinishedAt(), notNullValue());
    }

    @Test
    public void getNextSearchPage_should_cancelTheTrinoQuery_when_aLaterPageWithMorePagesCannotBeConverted() {
        mockTrinoClient.setResponsePages(List.of(QUEUED_FIRST_PAGE, resultsPage("a", "2")));
        dataConnectAdapter.search(
                GA4GH_TYPE_ON_MISSING_COLUMN_QUERY, new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of(), null);

        assertThrows(QueryParsingException.class, () -> dataConnectAdapter.getNextSearchPage(
                "v1/statement/executing/q1/slug/1", "q1", new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of()));

        assertThat(mockTrinoClient.cancelledPages, Matchers.contains("v1/statement/executing/q1/slug/2"));
    }

    @Test
    public void getNextSearchPage_shouldNot_cancelTheTrinoQuery_when_itServesTheLastPage() {
        mockTrinoClient.setResponsePages(List.of(QUEUED_FIRST_PAGE, resultsPage("a", null)));
        dataConnectAdapter.search(GA4GH_TYPE_QUERY, new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of(), null);

        dataConnectAdapter.getNextSearchPage(
                "v1/statement/executing/q1/slug/1", "q1", new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of());

        assertThat(mockTrinoClient.cancelledPages, Matchers.empty());
    }

    @Test
    public void getNextSearchPage_should_finishTheQueryJob_when_trinoReportsTheQueryFailedOnALaterPage() {
        recordFinish(false);
        mockTrinoClient.setResponsePages(List.of(QUEUED_FIRST_PAGE, """
                {
                  "id" : "q1",
                  "nextUri" : null,
                  "error" : {
                    "failureInfo" : { "type" : "io.trino.spi.TrinoException", "message" : "constraint violated", "suppressed" : [ ], "stack" : [ ] },
                    "message" : "constraint violated",
                    "errorCode" : 16777216,
                    "errorName" : "JDBC_ERROR",
                    "errorType" : "EXTERNAL"
                  },
                  "stats" : { "state" : "FAILED" }
                }
                """));
        dataConnectAdapter.search(GA4GH_TYPE_QUERY, new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of(), null);

        assertThrows(TrinoInternalErrorException.class, () -> dataConnectAdapter.getNextSearchPage(
                "v1/statement/executing/q1/slug/1", "q1", new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of()));

        assertThat("finish time after Trino reported the query failed", currentQueryJob.getFinishedAt(), notNullValue());
    }

    @Test
    public void getNextSearchPage_shouldNot_finishTheQueryJob_when_trinoCannotBeRead() {
        recordFinish(false);
        mockTrinoClient.setResponsePages(List.of(QUEUED_FIRST_PAGE, "not a page"));
        dataConnectAdapter.search(GA4GH_TYPE_QUERY, new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of(), null);

        assertThrows(UncheckedIOException.class, () -> dataConnectAdapter.getNextSearchPage(
                "v1/statement/executing/q1/slug/1", "q1", new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of()));

        assertThat("stored query text after Trino could not be read", currentQueryJob.getQuery(), equalTo(GA4GH_TYPE_QUERY));
        assertThat("finish time after Trino could not be read", currentQueryJob.getFinishedAt(), nullValue());
    }

    @Test
    public void getNextSearchPage_should_refuseThePage_when_theQueryJobHasFinishedAndItsTextWasCleared() {
        recordFinish(true);
        mockTrinoClient.setResponsePages(List.of(QUEUED_FIRST_PAGE, resultsPage("a", null), resultsPage("a", null)));
        dataConnectAdapter.search(INSERT_STATEMENT, new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of(), null);
        dataConnectAdapter.getNextSearchPage(
                "v1/statement/executing/q1/slug/1", "q1", new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of());

        InvalidQueryJobException refused = assertThrows(InvalidQueryJobException.class, () -> dataConnectAdapter.getNextSearchPage(
                "v1/statement/executing/q1/slug/1", "q1", new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of()));

        assertThat(refused.getQueryJobId(), equalTo("q1"));
    }

    @Test
    public void getNextSearchPage_should_applyGa4ghType_when_aSelectQueryJobHasFinished() {
        recordFinish(false);
        mockTrinoClient.setResponsePages(List.of(QUEUED_FIRST_PAGE, resultsPage("a", null), resultsPage("a", null)));
        dataConnectAdapter.search(GA4GH_TYPE_QUERY, new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of(), null);
        dataConnectAdapter.getNextSearchPage(
                "v1/statement/executing/q1/slug/1", "q1", new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of());

        TableData pageReadAgain = dataConnectAdapter.getNextSearchPage(
                "v1/statement/executing/q1/slug/1", "q1", new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of());

        assertThat("ga4gh_type on a page read again after the job finished",
                pageReadAgain.getDataModel().getProperties().get("col1").getRef(), equalTo("http://example.com/col1-schema"));
    }

    @Test
    public void getNextSearchPage_shouldNot_finishTheQueryJob_when_theRequestComesFromAnotherNetwork() {
        recordFinish(false);
        mockTrinoClient.setResponsePages(List.of(QUEUED_FIRST_PAGE, resultsPage("a", null)));
        dataConnectAdapter.search(GA4GH_TYPE_QUERY, new MockHttpServletRequest(), TRE_1, Map.of(), null);

        assertThrows(InvalidQueryJobException.class, () -> dataConnectAdapter.getNextSearchPage(
                "v1/statement/executing/q1/slug/1", "q1", new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of()));

        assertThat("stored query text after a refused page read", currentQueryJob.getQuery(), equalTo(GA4GH_TYPE_QUERY));
        verify(queryJobDao, never()).setFinishedAt(any(), any(), any());
    }

    @Test
    public void biFunctionPattern_should_matchOnlyAGa4ghTypeCall() {
        String jsonFunctionQuery = "select id, phenopacket from sample_phenopackets.ga4gh_tables.gecco_phenopackets " +
                "where json_extract_scalar(pp.phenopacket, '$.subject.sex') = 'MALE' limit 3";
        assertFalse(TrinoDataConnectAdapter.biFunctionPattern.matcher(jsonFunctionQuery).find());

        String ga4ghTypeFunctionQuery = "SELECT ga4gh_type(bogusfield, '$ref:http://path/to/whatever.com') FROM tableX";
        assertTrue(TrinoDataConnectAdapter.biFunctionPattern.matcher(ga4ghTypeFunctionQuery).find());
    }

    @Test
    public void getTableData_should_reject_aTableNameThatIsNotAQualifiedIdentifier() {
        // A raw path segment carrying SQL beyond a table name, reachable anonymously via /table/{name}/data.
        // mockTrinoClient.setResponsePages() is deliberately not called: if this reached Trino, the mock would throw
        // IllegalStateException instead of TrinoBadlyQualifiedNameException, failing this test for the right reason
        // to show a validation bypass.
        String injectionPayload = "memory.default.sqli_base,(VALUES(31337))";

        try {
            dataConnectAdapter.getTableData(injectionPayload, new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of());
            fail("Expected a table name carrying extra SQL to be rejected");
        } catch (TrinoBadlyQualifiedNameException expected) {
            assertThat(expected.getMessage(), containsString(injectionPayload));
        }
    }

    @Test
    public void getTableInfo_should_reject_aTableNameThatIsNotAQualifiedIdentifier() {
        String injectionPayload = "memory.default.sqli_base,(VALUES(31337))";

        try {
            dataConnectAdapter.getTableInfo(injectionPayload, new MockHttpServletRequest(), Map.of());
            fail("Expected a table name carrying extra SQL to be rejected");
        } catch (TrinoBadlyQualifiedNameException expected) {
            assertThat(expected.getMessage(), containsString(injectionPayload));
        }
    }

    @Test
    public void getTableData_should_handleArrayWithNullEntries() {
        mockTrinoClient.setResponsePages(List.of(
                //language=json
                """
                    {
                        "id": "fake-req-1",
                        "nextUri": "http://example.com/fake-req-2"
                    }
                """,
                //language=json
                """
                    {
                        "id": "fake-req-1",
                        "columns": [
                            {
                                "name": "col1",
                                "typeSignature": {
                                    "arguments": [
                                        {
                                            "value": {
                                                "rawType": "string"
                                            }
                                        }
                                    ],
                                    "rawType": "array"
                                }
                            }
                        ],
                        "data": [
                            [[ "a", "b", null, "a", null ]]
                        ]
                    }
                """
        ));

        // When I try to get table data
        dataConnectAdapter.getTableData("collections.c1.t1", new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of());
        TableData tableData = dataConnectAdapter.getNextSearchPage(
                "v1/statement/executing/fake-req-1/slug/1", "fake-req-1", new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of());

        // Then
        assertThat("Ensure that the field is not empty",
                (Collection<?>) tableData.getData().getFirst().get("col1"), not(empty()));
        assertThat("Ensure that null is included",
                (Collection<?>) tableData.getData().getFirst().get("col1"), containsInRelativeOrder("a", "b", null));
    }

    @Test
    public void getTableData_should_handleNullArray() {
        mockTrinoClient.setResponsePages(List.of(
                //language=json
                """
                    {
                        "id": "fake-req-1",
                        "nextUri": "http://example.com/fake-req-2"
                    }
                """,
                //language=json
                """
                    {
                        "id": "fake-req-1",
                        "columns": [
                            {
                                "name": "col1",
                                "typeSignature": {
                                    "arguments": [
                                        {
                                            "value": {
                                                "rawType": "string"
                                            }
                                        }
                                    ],
                                    "rawType": "array"
                                }
                            }
                        ],
                        "data": [
                            [null]
                        ]
                    }
                """
        ));

        // When I try to get table data
        dataConnectAdapter.getTableData("collections.c1.t1", new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of());
        TableData tableData = dataConnectAdapter.getNextSearchPage(
                "v1/statement/executing/fake-req-1/slug/1", "fake-req-1", new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of());

        // Then
        assertThat("Ensure that the field is null",
                tableData.getData().getFirst().get("col1"), Matchers.nullValue());
    }

    @Test
    public void getTableData_should_handleMapWithIntegerKey() {
        mockTrinoClient.setResponsePages(List.of(
                //language=json
                """
                    {
                        "id": "fake-req-1",
                        "nextUri": "http://example.com/fake-req-2"
                    }
                """,
                //language=json
                """
                    {
                       "id" : "fake-req-1",
                       "columns" : [ {
                         "name" : "value_counts",
                         "type" : "map(integer, bigint)",
                         "typeSignature" : {
                           "rawType" : "map",
                           "arguments" : [ {
                             "kind" : "TYPE",
                             "value" : {
                               "rawType" : "integer",
                               "arguments" : [ ]
                             }
                           }, {
                             "kind" : "TYPE",
                             "value" : {
                               "rawType" : "bigint",
                               "arguments" : [ ]
                             }
                           } ]
                         }
                       } ],
                       "data" : [ [ {
                         "1" : 1
                       } ] ]
                     }
                """
        ));

        // When I try to get table data
        dataConnectAdapter.getTableData("collections.c1.t1", new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of());
        TableData tableData = dataConnectAdapter.getNextSearchPage(
                "v1/statement/executing/fake-req-1/slug/1", "fake-req-1", new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of());

        // Then
        Map<?, ?> valueCountsRow = (Map<?, ?>) tableData.getData().getFirst().get("value_counts");
        assertThat("The integer key should have converted to a string",
                valueCountsRow.keySet().iterator().next(), instanceOf(String.class));
        assertThat("The bigint value should have converted to a string",
                valueCountsRow.keySet().iterator().next(), instanceOf(String.class));
    }

    @Test
    public void getTableData_should_handleNullMapValue() {
        mockTrinoClient.setResponsePages(List.of(
                //language=json
                """
                    {
                        "id": "fake-req-1",
                        "nextUri": "http://example.com/fake-req-2"
                    }
                """,
                //language=json
                """
                    {
                       "id" : "fake-req-1",
                       "columns" : [ {
                         "name" : "value_counts",
                         "type" : "map(integer, bigint)",
                         "typeSignature" : {
                           "rawType" : "map",
                           "arguments" : [ {
                             "kind" : "TYPE",
                             "value" : {
                               "rawType" : "integer",
                               "arguments" : [ ]
                             }
                           }, {
                             "kind" : "TYPE",
                             "value" : {
                               "rawType" : "bigint",
                               "arguments" : [ ]
                             }
                           } ]
                         }
                       } ],
                       "data" : [ [ null ] ]
                     }
                """
        ));

        // When I try to get table data
        dataConnectAdapter.getTableData("collections.c1.t1", new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of());
        TableData tableData = dataConnectAdapter.getNextSearchPage(
                "v1/statement/executing/fake-req-1/slug/1", "fake-req-1", new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of());

        // Then
        assertThat("The row value should be null",
                tableData.getData().getFirst().get("value_counts"), nullValue());
    }

    @Test
    public void getTableData_should_includeDataModel_when_supplierProvidesOne_and_tableIsEmpty() {
        mockTrinoClient.setResponsePages(List.of(
                //language=json
                """
                    {
                        "id": "fake-req-1",
                        "nextUri": "http://example.com/fake-req-2"
                    }
                 """,
                //language=json
                """
                    {
                        "id": "fake-req-1",
                        "columns": [
                            { "name": "col1", "typeSignature": { "rawType": "varchar" } }
                        ],
                        "data": []
                    }
                """
        ));

        // When I try to get table data
        dataConnectAdapter.getTableData("collections.c1.t1", new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of());
        TableData tableData = dataConnectAdapter.getNextSearchPage(
                "v1/statement/executing/fake-req-1/slug/1", "fake-req-1", new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of());

        // Then
        assertThat("Adapter should not have found a row of data (this tests that we've mocked Trino correctly)",
                tableData.getData(), empty());
        assertThat("Should get the data model produced by the supplier",
                tableData.getDataModel(), equalTo(fakeDataModel));
    }

    @Test
    public void getTableData_should_includeDataModel_when_supplierProvidesOne_and_tableIsNotEmpty() {
        mockTrinoClient.setResponsePages(List.of(
                //language=json
                """
                    {
                        "id": "fake-req-1",
                        "nextUri": "http://example.com/fake-req-2"
                    }
                """,
                //language=json
                """
                    {
                        "id": "fake-req-1",
                        "columns": [
                            { "name": "col1", "typeSignature": { "rawType": "varchar" } }
                        ],
                        "data": [
                            [ "val1" ]
                        ]
                    }
                """
        ));

        // When I try to get table data
        dataConnectAdapter.getTableData("collections.c1.t1", new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of());
        TableData tableData = dataConnectAdapter.getNextSearchPage(
                "v1/statement/executing/fake-req-1/slug/1", "fake-req-1", new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of());

        // Then
        assertThat("Adapter should have found a row of data (this tests that we've mocked Trino correctly)",
                tableData.getData(), containsInAnyOrder(hasEntry("col1", "val1")));
        assertThat("Should get the data model produced by the supplier",
                tableData.getDataModel(), equalTo(fakeDataModel));
    }

    @Test
    public void getTableData_should_generateADataModel_when_supplierProvidesNone_and_tableIsNotEmpty() {
        mockTrinoClient.setResponsePages(List.of(
                //language=json
                """
                        {
                            "id": "fake-req-1",
                            "nextUri": "http://example.com/fake-req-2"
                        }
                        """,
                //language=json
                """
                        {
                            "id": "fake-req-1",
                            "columns": [
                                { "name": "col1", "typeSignature": { "rawType": "varchar" } }
                            ],
                            "data": [
                                [ "val1" ]
                            ]
                        }
                        """
        ));
        fakeDataModel = null;

        // When I try to get table data
        dataConnectAdapter.getTableData("collections.c1.t1", new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of());
        TableData tableData = dataConnectAdapter.getNextSearchPage(
                "v1/statement/executing/fake-req-1/slug/1", "fake-req-1", new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of());

        // Then
        assertThat("Adapter should have found a row of data (this tests that we've mocked Trino correctly)",
                tableData.getData(), containsInAnyOrder(hasEntry("col1", "val1")));
        assertThat("Should get the auto-generated data model",
                tableData.getDataModel(), notNullValue());
        assertThat("Should get the auto-generated data model",
                tableData.getDataModel().getDescription(), equalTo("Automatically generated schema"));
    }

    @Test
    public void getTableData_shouldNot_generateADataModel_when_supplierProvidesNone_and_tableIsEmpty() {
        mockTrinoClient.setResponsePages(List.of(
                //language=json
                """
                        {
                            "id": "fake-req-1",
                            "nextUri": "http://example.com/fake-req-2"
                        }
                        """,
                //language=json
                """
                        {
                            "id": "fake-req-1",
                            "data": []
                        }
                        """
        ));
        fakeDataModel = null;

        // When I try to get table data
        dataConnectAdapter.getTableData("collections.c1.t1", new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of());
        TableData tableData = dataConnectAdapter.getNextSearchPage(
                "v1/statement/executing/fake-req-1/slug/1", "fake-req-1", new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of());

        // Then
        assertThat("Adapter should not have found a row of data (this tests that we've mocked Trino correctly)",
                tableData.getData(), empty());
        assertThat("Should not get a data model because there was none supplied and Trino gave no column metadata",
                tableData.getDataModel(), nullValue());
    }

    @Test
    public void getTableData_should_generateADataModel_when_supplierProvidesNone_and_trinoResponseHasColumnInfo() {
        mockTrinoClient.setResponsePages(List.of(
                //language=json
                """
                    {
                        "id": "fake-req-1",
                        "nextUri": "http://example.com/fake-req-2"
                    }
                """,
                //language=json
                """
                    {
                        "id": "fake-req-1",
                        "columns": [
                            { "name": "col1", "typeSignature": { "rawType": "varchar" } }
                        ],
                        "data": []
                    }
                 """
        ));
        fakeDataModel = null;

        // When I try to get table data
        dataConnectAdapter.getTableData("collections.c1.t1", new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of());
        TableData tableData = dataConnectAdapter.getNextSearchPage(
                "v1/statement/executing/fake-req-1/slug/1", "fake-req-1", new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of());

        // Then
        assertThat("Adapter should not have found a row of data (this tests that we've mocked Trino correctly)",
                tableData.getData(), empty());
        assertThat("Should get a data model generated from the column info",
                tableData.getDataModel().getDescription(), equalTo("Automatically generated schema"));
    }

    @Test
    public void getTableData_should_returnHttp401_when_trinoClientFindsMagicStringInThrowable() {
        mockTrinoClient.setResponsePages(List.of(
                //language=json
                """
                        {
                          "id" : "20241008_160203_00004_gexz2",
                          "infoUri" : "https://localhost:8091/ui/query.html?20241008_160203_00004_gexz2",
                          "nextUri" : null,
                          "error" : {
                            "failureInfo" : {
                              "type" : "io.trino.spi.security.AccessDeniedException",
                              "message" : "Access Denied: HTTP 401: The Token has expired on 2024-10-08T00:51:16Z.",
                              "errorInfo" : {
                                "code" : "4",
                                "name" : "PERMISSION_DENIED",
                                "type" : "USER_ERROR"
                              },
                              "cause" : null,
                              "suppressed" : [ ],
                              "stack" : [
                                "com.dnastack.trino.plugin.PublisherSystemAccessControlFactory.lambda$create$0(PublisherSystemAccessControlFactory.java:163)",
                                "jdk.proxy17/jdk.proxy17.$Proxy618.checkCanSelectFromColumns(Unknown Source)",
                                "io.trino.security.AccessControlManager.lambda$checkCanSelectFromColumns$97(AccessControlManager.java:1098)",
                                "io.trino.security.AccessControlManager.systemAuthorizationCheck(AccessControlManager.java:1490)",
                                "io.trino.security.AccessControlManager.checkCanSelectFromColumns(AccessControlManager.java:1098)",
                                "io.trino.security.ForwardingAccessControl.checkCanSelectFromColumns(ForwardingAccessControl.java:422)",
                                "io.trino.tracing.TracingAccessControl.checkCanSelectFromColumns(TracingAccessControl.java:610)",
                                "io.trino.sql.analyzer.Analyzer.lambda$analyze$0(Analyzer.java:104)",
                                "java.base/java.util.LinkedHashMap.forEach(LinkedHashMap.java:986)",
                                "io.trino.sql.analyzer.Analyzer.lambda$analyze$1(Analyzer.java:103)",
                                "java.base/java.util.LinkedHashMap.forEach(LinkedHashMap.java:986)",
                                "io.trino.sql.analyzer.Analyzer.analyze(Analyzer.java:102)",
                                "io.trino.sql.analyzer.Analyzer.analyze(Analyzer.java:86)",
                                "io.trino.execution.SqlQueryExecution.analyze(SqlQueryExecution.java:285)",
                                "io.trino.execution.SqlQueryExecution.<init>(SqlQueryExecution.java:218)",
                                "io.trino.execution.SqlQueryExecution$SqlQueryExecutionFactory.createQueryExecution(SqlQueryExecution.java:892)",
                                "io.trino.dispatcher.LocalDispatchQueryFactory.lambda$createDispatchQuery$0(LocalDispatchQueryFactory.java:153)",
                                "io.trino.$gen.Trino_445____20241008_160046_2.call(Unknown Source)",
                                "com.google.common.util.concurrent.TrustedListenableFutureTask$TrustedFutureInterruptibleTask.runInterruptibly(TrustedListenableFutureTask.java:131)",
                                "com.google.common.util.concurrent.InterruptibleTask.run(InterruptibleTask.java:76)",
                                "com.google.common.util.concurrent.TrustedListenableFutureTask.run(TrustedListenableFutureTask.java:82)",
                                "java.base/java.util.concurrent.ThreadPoolExecutor.runWorker(ThreadPoolExecutor.java:1144)",
                                "java.base/java.util.concurrent.ThreadPoolExecutor$Worker.run(ThreadPoolExecutor.java:642)",
                                "java.base/java.lang.Thread.run(Thread.java:1570)"
                              ]
                            },
                            "message" : "Access Denied: HTTP 401: The Token has expired on 2024-10-08T00:51:16Z.",
                            "errorCode" : 4,
                            "errorName" : "PERMISSION_DENIED",
                            "errorType" : "USER_ERROR"
                          },
                          "columns" : null,
                          "data" : null,
                          "stats" : {
                            "state" : "FAILED"
                          }
                        }
                        """
        ));
        fakeDataModel = null;

        // When I try to get table data
        try {
            dataConnectAdapter.getTableData("collections.c1.t1", new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of());
            fail("Should have thrown a TrinoUserUnauthorizedException");
        } catch (TrinoUserUnauthorizedException e) {

            // then the exception should propagate an HTTP 401 status
            assertThat(e.getHttpStatus(), equalTo(HttpStatus.UNAUTHORIZED));

            // and the exception should contain the text of the underlying Trino error message
            assertThat(e.getMessage(), containsString("The Token has expired on 2024-10-08T00:51:16Z."));
        }
    }

    /** The access-control plugin raises UNKNOWN_TENANT when collection-service doesn't know the query's tenant. */
    @Test
    public void getTableData_should_throwTrinoUnknownTenantException_when_trinoReportsUnknownTenant() {
        mockTrinoClient.setResponsePages(List.of(
                //language=json
                """
                        {
                          "id" : "20261120_201808_00007_abcde",
                          "nextUri" : null,
                          "error" : {
                            "failureInfo" : {
                              "type" : "io.trino.spi.TrinoException",
                              "message" : "GET http://localhost:8093/tenants/64edd538-ca11-4d34-8b50-8388917a45b5/access-check/resources does not know the request's tenant, possibly because it hasn't learned of it yet",
                              "errorInfo" : {
                                "code" : "228917248",
                                "name" : "UNKNOWN_TENANT",
                                "type" : "EXTERNAL"
                              },
                              "cause" : null,
                              "suppressed" : [ ],
                              "stack" : [ ]
                            },
                            "message" : "GET http://localhost:8093/tenants/64edd538-ca11-4d34-8b50-8388917a45b5/access-check/resources does not know the request's tenant, possibly because it hasn't learned of it yet",
                            "errorCode" : 228917248,
                            "errorName" : "UNKNOWN_TENANT",
                            "errorType" : "EXTERNAL"
                          },
                          "columns" : null,
                          "data" : null,
                          "stats" : {
                            "state" : "FAILED"
                          }
                        }
                        """
        ));
        fakeDataModel = null;

        try {
            dataConnectAdapter.getTableData("collections.c1.t1", new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of());
            fail("Should have thrown a TrinoUnknownTenantException");
        } catch (TrinoUnknownTenantException e) {
            assertThat(e.getHttpStatus(), equalTo(HttpStatus.SERVICE_UNAVAILABLE));
        }
    }

    @Test
    public void getTables_should_returnAnEmptyTableList_when_thereAreNoCatalogs() {
        mockTrinoClient.setResponsePages(List.of(
                //language=json
                """
                        {
                            "id": "catalog-req-1",
                            "columns": [ { "name": "Catalog", "typeSignature": { "rawType": "varchar" } } ],
                            "data": []
                        }
                        """
        ));

        TablesList tablesList = dataConnectAdapter.getTables(new MockHttpServletRequest(), Map.of());

        assertThat(tablesList.getTableInfos(), empty());
        assertThat(tablesList.getPagination(), nullValue());
        assertThat(tablesList.getIndex(), nullValue());
    }

    @Test
    public void getTablesByCatalogAndSchema_should_linkToTheNextSchema_when_theCatalogHasMoreSchemas() {
        String targetCatalog = "catalog1";
        String targetSchema = "schemaA";
        String nextSchema = "schemaB";
        when(mockApplicationConfig.getHiddenCatalogs()).thenReturn(Collections.emptySet());

        mockTrinoClient.setResponsePages(List.of(
                // 1. Catalog query
                //language=json
                """
                        {
                            "id": "catalog-req",
                            "columns": [ { "name": "Catalog", "typeSignature": { "rawType": "varchar" } } ],
                            "data": [ ["catalog1"], ["catalog2"] ]
                        }
                        """,
                // 2. Schema query for targetCatalog ("catalog1")
                //language=json
                """
                        {
                            "id": "schema-req-cat1",
                            "columns": [ { "name": "schema_name", "typeSignature": { "rawType": "varchar" } } ],
                            "data": [ ["schemaA"], ["schemaB"], ["information_schema"] ]
                        }
                        """,
                // 3. Table query for targetCatalog.targetSchema ("catalog1"."schemaA")
                //language=json
                """
                        {
                            "id": "tables-req-cat1-schA",
                             "columns": [
                                { "name": "table_catalog", "typeSignature": { "rawType": "varchar" } },
                                { "name": "table_schema", "typeSignature": { "rawType": "varchar" } },
                                { "name": "table_name", "typeSignature": { "rawType": "varchar" } }
                            ],
                            "data": [ ["catalog1", "schemaA", "table1"] ],
                            "stats": { "state": "FINISHED" }
                        }
                        """
        ));

        MockHttpServletRequest request = createRequestWithForwardedHeaders();
        Map<String, String> credentials = Map.of();

        TablesList tablesList = dataConnectAdapter.getTablesByCatalogAndSchema(targetCatalog, targetSchema, request, credentials);

        assertThat(tablesList.getTableInfos(), hasSize(1));
        assertThat(tablesList.getTableInfos().getFirst().getName(), equalTo("catalog1.schemaA.table1"));
        assertNotNull(tablesList.getPagination());
        assertNotNull(tablesList.getPagination().getNextPageUrl());

        String expectedNextLink = getExpectedBaseUrl() + "/tables/catalog/" + targetCatalog + "/schema/" + nextSchema;
        assertThat(tablesList.getPagination().getNextPageUrl().toString(), equalTo(expectedNextLink));
        assertNull(tablesList.getErrors());
    }

    @Test
    public void getTablesByCatalogAndSchema_should_linkToTheFirstSchemaOfTheNextCatalog_when_thisIsTheCatalogsLastSchema() {
        // Arrange
        String targetCatalog = "catalog1";
        String targetSchema = "schemaA"; // The only schema in catalog1
        String nextCatalog = "catalog2";
        String firstSchemaInNextCatalog = "schemaC"; // Needed for link generation
        when(mockApplicationConfig.getHiddenCatalogs()).thenReturn(Collections.emptySet());

        mockTrinoClient.setResponsePages(List.of(
                // 1. Consumed by: getTrinoCatalogs
                //language=json
                """
                        {
                            "id": "catalog-req",
                            "columns": [ { "name": "Catalog", "typeSignature": { "rawType": "varchar" } } ],
                            "data": [ ["catalog1"], ["catalog2"] ],
                            "stats": { "state": "FINISHED" }
                        }
                        """,
                // 2. Consumed by: getTrinoSchema("catalog1", ...)
                //language=json
                """
                        {
                            "id": "schema-req-cat1",
                            "columns": [ { "name": "schema_name", "typeSignature": { "rawType": "varchar" } } ],
                            "data": [ ["schemaA"] ],
                            "stats": { "state": "FINISHED" }
                        }
                        """,
                // 3. Consumed by: getTrinoSchema("catalog2", ...) -- Called BEFORE table fetch in fixed logic
                //language=json
                """
                        {
                            "id": "schema-req-cat2",
                            "columns": [ { "name": "schema_name", "typeSignature": { "rawType": "varchar" } } ],
                            "data": [ ["schemaC"], ["schemaD"] ],
                            "stats": { "state": "FINISHED" }
                        }
                        """,
                // 4. Consumed by: searchAll for tables in catalog1.schemaA -- Called LAST
                //language=json
                """
                        {
                            "id": "tables-req-cat1-schA",
                             "columns": [
                                { "name": "table_catalog", "typeSignature": { "rawType": "varchar" } },
                                { "name": "table_schema", "typeSignature": { "rawType": "varchar" } },
                                { "name": "table_name", "typeSignature": { "rawType": "varchar" } }
                            ],
                            "data": [ ["catalog1", "schemaA", "table1"] ],
                            "stats": { "state": "FINISHED" }
                        }
                        """
        ));

        MockHttpServletRequest request = createRequestWithForwardedHeaders();

        TablesList tablesList = dataConnectAdapter.getTablesByCatalogAndSchema(targetCatalog, targetSchema, request, Map.of());

        // Assert
        assertThat("Should return 1 table info based on mock data", tablesList.getTableInfos(), hasSize(1));
        assertThat(tablesList.getTableInfos().getFirst().getName(), equalTo("catalog1.schemaA.table1"));
        assertNotNull(tablesList.getPagination());
        assertNotNull(tablesList.getPagination().getNextPageUrl());
        String expectedNextLink = getExpectedBaseUrl() + "/tables/catalog/" + nextCatalog + "/schema/" + firstSchemaInNextCatalog;
        assertThat(tablesList.getPagination().getNextPageUrl().toString(), equalTo(expectedNextLink));
        assertNull(tablesList.getErrors());
    }

    @Test
    public void getTablesByCatalogAndSchema_shouldNot_returnPagination_when_thisIsTheLastSchemaOfTheLastCatalog() {

        String targetCatalog = "catalog1";
        String targetSchema = "schemaA"; // The only schema in the only catalog
        when(mockApplicationConfig.getHiddenCatalogs()).thenReturn(Collections.emptySet());

        mockTrinoClient.setResponsePages(List.of(
                // 1. Catalog query
                //language=json
                """
                        {
                            "id": "catalog-req",
                            "columns": [ { "name": "Catalog", "typeSignature": { "rawType": "varchar" } } ],
                            "data": [ ["catalog1"] ]
                        }
                        """,
                // 2. Schema query for targetCatalog ("catalog1")
                //language=json
                """
                        {
                            "id": "schema-req-cat1",
                            "columns": [ { "name": "schema_name", "typeSignature": { "rawType": "varchar" } } ],
                            "data": [ ["schemaA"] ]
                        }
                        """,
                // 3. Table query for targetCatalog.targetSchema ("catalog1"."schemaA")
                //language=json
                """
                        {
                            "id": "tables-req-cat1-schA",
                             "columns": [
                                { "name": "table_catalog", "typeSignature": { "rawType": "varchar" } },
                                { "name": "table_schema", "typeSignature": { "rawType": "varchar" } },
                                { "name": "table_name", "typeSignature": { "rawType": "varchar" } }
                            ],
                            "data": [ ["catalog1", "schemaA", "table1"] ],
                            "stats": { "state": "FINISHED" }
                        }
                        """
        ));

        MockHttpServletRequest request = createRequestWithForwardedHeaders();


        TablesList tablesList = dataConnectAdapter.getTablesByCatalogAndSchema(targetCatalog, targetSchema, request, Map.of());


        assertThat(tablesList.getTableInfos(), hasSize(1));
        assertNull("Pagination should be null for last schema of last catalog", tablesList.getPagination());
        assertNull(tablesList.getError());
    }

    @Test(expected = TrinoNoSuchCatalogException.class)
    public void getTablesByCatalogAndSchema_should_throwTrinoNoSuchCatalogException_when_theCatalogDoesNotExist() {

        String targetCatalog = "nonexistent";
        when(mockApplicationConfig.getHiddenCatalogs()).thenReturn(Collections.emptySet());

        mockTrinoClient.setResponsePages(List.of(
                // 1. Response for catalog query (doesn't contain targetCatalog)
                //language=json
                """
                        {
                            "id": "catalog-req",
                            "columns": [ { "name": "Catalog", "typeSignature": { "rawType": "varchar" } } ],
                            "data": [ ["other_catalog"] ]
                        }
                        """
        ));
        MockHttpServletRequest request = createRequestWithForwardedHeaders();

        dataConnectAdapter.getTablesByCatalogAndSchema(targetCatalog, "anySchema", request, Map.of());
    }


    @Test(expected = TrinoNoSuchCatalogException.class)
    public void getTablesByCatalogAndSchema_should_throwTrinoNoSuchCatalogException_when_theSchemaDoesNotExist() {

        String targetCatalog = "catalog1";
        String targetSchema = "nonexistentSchema";
        when(mockApplicationConfig.getHiddenCatalogs()).thenReturn(Collections.emptySet());

        mockTrinoClient.setResponsePages(List.of(
                // 1. Catalog query
                //language=json
                """
                        {
                            "id": "catalog-req",
                            "columns": [ { "name": "Catalog", "typeSignature": { "rawType": "varchar" } } ],
                            "data": [ ["catalog1"] ]
                        }
                        """,
                // 2. Schema query for targetCatalog ("catalog1") - doesn't contain targetSchema
                //language=json
                """
                        {
                            "id": "schema-req-cat1",
                            "columns": [ { "name": "schema_name", "typeSignature": { "rawType": "varchar" } } ],
                            "data": [ ["schemaA"], ["schemaB"] ]
                        }
                        """
        ));
        MockHttpServletRequest request = createRequestWithForwardedHeaders();

        dataConnectAdapter.getTablesByCatalogAndSchema(targetCatalog, targetSchema, request, Map.of());
    }

    @Test(expected = TrinoNoSuchCatalogException.class)
    public void getTablesByCatalogAndSchema_should_throwTrinoNoSuchCatalogException_when_theSchemaIsInformationSchema() {

        String targetCatalog = "catalog1";
        String targetSchema = "information_schema";
        when(mockApplicationConfig.getHiddenCatalogs()).thenReturn(Collections.emptySet());

        mockTrinoClient.setResponsePages(List.of(
                // 1. Catalog query
                //language=json
                """
                        {
                            "id": "catalog-req",
                            "columns": [ { "name": "Catalog", "typeSignature": { "rawType": "varchar" } } ],
                            "data": [ ["catalog1"] ]
                        }
                        """,
                // 2. Schema query for targetCatalog ("catalog1") - contains information_schema, but it should be filtered
                //language=json
                """
                        {
                            "id": "schema-req-cat1",
                            "columns": [ { "name": "schema_name", "typeSignature": { "rawType": "varchar" } } ],
                            "data": [ ["schemaA"], ["information_schema"] ]
                        }
                        """
        ));
        MockHttpServletRequest request = createRequestWithForwardedHeaders();

        dataConnectAdapter.getTablesByCatalogAndSchema(targetCatalog, targetSchema, request, Map.of());
    }

    @Test
    public void getTablesByCatalogAndSchema_shouldNot_returnPagination_when_theOnlyCatalogHasOneSchema() {
        String targetCatalog = "catalog1";
        String targetSchema  = "schemaA";          // only schema in the catalog

        when(mockApplicationConfig.getHiddenCatalogs()).thenReturn(Collections.emptySet());

        mockTrinoClient.setResponsePages(List.of(
                // 1. Catalog query  → only one catalog
                //language=json
                """
                {
                    "id": "catalog-req",
                    "columns": [ { "name": "Catalog",
                                   "typeSignature": { "rawType": "varchar" } } ],
                    "data": [ ["catalog1"] ]
                }
                """,
                // 2. Schema query for catalog1 → only one schema
                //language=json
                """
                {
                    "id": "schema-req-cat1",
                    "columns": [ { "name": "schema_name",
                                   "typeSignature": { "rawType": "varchar" } } ],
                    "data": [ ["schemaA"] ]
                }
                """,
                // 3. Table query for catalog1.schemaA
                //language=json
                """
                {
                    "id": "tables-req-cat1-schA",
                    "columns": [
                        { "name": "table_catalog", "typeSignature": { "rawType": "varchar" } },
                        { "name": "table_schema",  "typeSignature": { "rawType": "varchar" } },
                        { "name": "table_name",    "typeSignature": { "rawType": "varchar" } }
                    ],
                    "data": [ ["catalog1", "schemaA", "table1"] ],
                    "stats": { "state": "FINISHED" }
                }
                """
        ));

        MockHttpServletRequest request = createRequestWithForwardedHeaders();
        Map<String, String> credentials = Map.of();

        TablesList tablesList = dataConnectAdapter
                .getTablesByCatalogAndSchema(targetCatalog, targetSchema, request, credentials);

        assertThat(tablesList.getTableInfos(), hasSize(1));
        assertThat(tablesList.getTableInfos().getFirst().getName(),
                equalTo("catalog1.schemaA.table1"));

        assertNull(tablesList.getPagination());
        assertNull(tablesList.getErrors());
    }

    @Test
    public void quoteTableNamesInQuery_should_quoteTableNameStartingWithDigit() {
        // Table names starting with a digit (e.g., "03_test") cause Trino parsing errors if unquoted
        String query = "SELECT * FROM bigquery_catalog.some_dataset.03_test_table WHERE id = 1";
        String result = ReflectionTestUtils.invokeMethod(dataConnectAdapter, "quoteTableNamesInQuery", query);
        assertThat(result, equalTo("SELECT * FROM \"bigquery_catalog\".\"some_dataset\".\"03_test_table\" WHERE id = 1"));
    }

    @Test
    public void search_should_stampTheQueryJobWithTheRequestTenant() {
        UUID tenantId = UUID.randomUUID();
        mockTrinoClient.setResponsePages(List.of(
                //language=json
                """
                        {
                            "id": "fake-req-1",
                            "nextUri": "http://example.com/fake-req-2"
                        }
                        """
        ));

        tenantContextAccessor.runAs(tenantId, () ->
                dataConnectAdapter.search("SELECT 1", new MockHttpServletRequest(), NetworkOrigin.NO_PRIVATE_NETWORK, Map.of(), null));

        assertThat(currentQueryJob.getTenantId(), equalTo(tenantId));
    }

    @Test
    public void getTablesByCatalogAndSchema_shouldNot_serveOneTenantsCatalogListingToAnother() {
        // The catalogs Trino answers with depend on who is asking, and an anonymous caller supplies no token to
        // tell one tenant from another. Each tenant here sees a catalog the other cannot: if the listing were
        // cached under one key for both, the second tenant would be told its own catalog does not exist.
        mockTrinoClient.setResponsePages(List.of(
                catalogsPage("catalog_a"), schemasPage("schema_a"), tablesPage("catalog_a", "schema_a", "table_a"),
                catalogsPage("catalog_b"), schemasPage("schema_b"), tablesPage("catalog_b", "schema_b", "table_b")));

        TablesList tablesOfA = tenantContextAccessor.runAs(UUID.randomUUID(), () ->
                dataConnectAdapter.getTablesByCatalogAndSchema("catalog_a", "schema_a", new MockHttpServletRequest(), Map.of()));
        TablesList tablesOfB = tenantContextAccessor.runAs(UUID.randomUUID(), () ->
                dataConnectAdapter.getTablesByCatalogAndSchema("catalog_b", "schema_b", new MockHttpServletRequest(), Map.of()));

        assertThat(tablesOfA.getTableInfos(), contains(hasProperty("name", equalTo("catalog_a.schema_a.table_a"))));
        assertThat(tablesOfB.getTableInfos(), contains(hasProperty("name", equalTo("catalog_b.schema_b.table_b"))));
    }

    @Test
    public void search_should_addressTheTenantInTheNextPageUrl_when_theRequestDid() {
        UUID tenantId = UUID.randomUUID();
        MockHttpServletRequest request = createRequestWithForwardedHeaders();
        request.setRequestURI("/tenants/" + tenantId + "/search");
        mockTrinoClient.setResponsePages(List.of(
                //language=json
                """
                        {
                            "id": "fake-req-1",
                            "nextUri": "http://trino.example.com/v1/statement/executing/fake-req-1/slug/1"
                        }
                        """
        ));

        TableData tableData = tenantContextAccessor.runAs(tenantId, () ->
                dataConnectAdapter.search("SELECT 1", request, NetworkOrigin.NO_PRIVATE_NETWORK, Map.of(), null));

        assertThat(tableData.getPagination().getNextPageUrl().toString(),
                equalTo(getExpectedBaseUrl() + "/tenants/" + tenantId
                        + "/search/v1/statement/executing/fake-req-1/slug/1?queryJobId=fake-req-1"));
    }

    @Test
    public void search_shouldNot_addressATenantInTheNextPageUrl_when_theRequestDidNot() {
        MockHttpServletRequest request = createRequestWithForwardedHeaders();
        request.setRequestURI("/search");
        mockTrinoClient.setResponsePages(List.of(
                //language=json
                """
                        {
                            "id": "fake-req-1",
                            "nextUri": "http://trino.example.com/v1/statement/executing/fake-req-1/slug/1"
                        }
                        """
        ));

        TableData tableData = dataConnectAdapter.search("SELECT 1", request, NetworkOrigin.NO_PRIVATE_NETWORK, Map.of(), null);

        assertThat(tableData.getPagination().getNextPageUrl().toString(),
                equalTo(getExpectedBaseUrl() + "/search/v1/statement/executing/fake-req-1/slug/1?queryJobId=fake-req-1"));
    }

    private static String catalogsPage(String... catalogs) {
        return """
                {
                    "id": "catalog-req",
                    "columns": [ { "name": "Catalog", "typeSignature": { "rawType": "varchar" } } ],
                    "data": [ %s ],
                    "stats": { "state": "FINISHED" }
                }
                """.formatted(Stream.of(catalogs).map("[\"%s\"]"::formatted).collect(Collectors.joining(", ")));
    }

    private static String schemasPage(String... schemas) {
        return """
                {
                    "id": "schema-req",
                    "columns": [ { "name": "schema_name", "typeSignature": { "rawType": "varchar" } } ],
                    "data": [ %s ],
                    "stats": { "state": "FINISHED" }
                }
                """.formatted(Stream.of(schemas).map("[\"%s\"]"::formatted).collect(Collectors.joining(", ")));
    }

    private static String tablesPage(String catalog, String schema, String table) {
        return """
                {
                    "id": "tables-req",
                    "columns": [
                        { "name": "table_catalog", "typeSignature": { "rawType": "varchar" } },
                        { "name": "table_schema", "typeSignature": { "rawType": "varchar" } },
                        { "name": "table_name", "typeSignature": { "rawType": "varchar" } }
                    ],
                    "data": [ ["%s", "%s", "%s"] ],
                    "stats": { "state": "FINISHED" }
                }
                """.formatted(catalog, schema, table);
    }
}
