package com.dnastack.ga4gh.dataconnect.repository;

import com.dnastack.ga4gh.dataconnect.DataConnectTrinoApplication;
import com.dnastack.tenancy.context.TenantId;
import io.zonky.test.db.AutoConfigureEmbeddedDatabase;
import org.jdbi.v3.core.Jdbi;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.junit4.SpringJUnit4ClassRunner;

import java.time.Instant;
import java.util.List;

import static io.zonky.test.db.AutoConfigureEmbeddedDatabase.DatabaseProvider.EMBEDDED;
import static io.zonky.test.db.AutoConfigureEmbeddedDatabase.RefreshMode.AFTER_EACH_TEST_METHOD;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Covers the statements that record a query job as finished. They clear the stored SQL text, which can hold literal
 * values from the caller's data, unless the statement is a SELECT, whose text later page reads need for ga4gh_type.
 */
@AutoConfigureEmbeddedDatabase(provider = EMBEDDED, refresh = AFTER_EACH_TEST_METHOD, type = AutoConfigureEmbeddedDatabase.DatabaseType.POSTGRES)
@RunWith(SpringJUnit4ClassRunner.class)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        classes = DataConnectTrinoApplication.class,
        properties = {"management.tracing.enabled=false", "tenant-lifecycle.enabled=false"}
)
@ActiveProfiles("no-auth")
public class QueryJobDaoTest {

    private static final String QUERY_JOB_ID = "20261222_120000_00001_abcde";
    private static final String OTHER_QUERY_JOB_ID = "20261222_120000_00002_abcde";
    private static final String QUERY = "INSERT INTO t VALUES ('example-value')";

    /** Statements whose text a finished job keeps: a query, after any leading whitespace, comments or parentheses. */
    private static final List<String> SELECTS = List.of(
            "SELECT * FROM t WHERE diagnosis = 'example-value'",
            "select ga4gh_type(col1, '$ref:http://example.com/s') from t",
            "  \n\tSELECT 1",
            "-- a note\nSELECT 1",
            "/* a note * with stars **/ SELECT 1",
            "/* first */ -- second\n  (SELECT 1)",
            "WITH v AS (SELECT 1) SELECT * FROM v");

    /** Statements whose text a finished job clears: anything that does not start as a query, and unsure cases. */
    private static final List<String> NOT_SELECTS = List.of(
            "INSERT INTO t SELECT * FROM u",
            "insert into t values (from_utf8(X'6e6f7465'))",
            "UPDATE t SET note = 'example-value'",
            "DELETE FROM t WHERE note = 'example-value'",
            "-- SELECT\nINSERT INTO t VALUES ('example-value')",
            "/* SELECT */ INSERT INTO t VALUES ('example-value')",
            "/* an unterminated comment SELECT 1",
            "SELECTED_NOTES",
            "CREATE TABLE t AS SELECT 1",
            "");

    @Autowired
    private Jdbi jdbi;

    private void runningQueryJob(String queryJobId) {
        runningQueryJob(queryJobId, QUERY);
    }

    private void runningQueryJob(String queryJobId, String query) {
        Instant now = Instant.now();
        jdbi.useExtension(QueryJobDao.class, dao -> dao.create(QueryJob.builder()
                .id(queryJobId)
                .tenantId(TenantId.MANAGEMENT.getValue())
                .query(query)
                .startedAt(now)
                .lastActivityAt(now)
                .nextPageUrl("v1/statement/executing/" + queryJobId + "/slug/1")
                .build()));
    }

    private QueryJob queryJob(String queryJobId) {
        return jdbi.withExtension(QueryJobDao.class, dao -> dao.get(TenantId.MANAGEMENT, queryJobId)).orElseThrow();
    }

    @Test
    public void setFinishedAt_should_clearTheQueryText() {
        runningQueryJob(QUERY_JOB_ID);

        jdbi.useExtension(QueryJobDao.class, dao -> dao.setFinishedAt(TenantId.MANAGEMENT, Instant.now(), QUERY_JOB_ID));

        QueryJob finished = queryJob(QUERY_JOB_ID);
        assertThat(finished.getFinishedAt()).as("finished_at").isNotNull();
        assertThat(finished.getQuery()).as("query text").isEmpty();
    }

    @Test
    public void setQueryFinishedAndLastActivityTime_should_clearTheQueryText() {
        runningQueryJob(QUERY_JOB_ID);

        jdbi.useExtension(QueryJobDao.class, dao -> dao.setQueryFinishedAndLastActivityTime(TenantId.MANAGEMENT, QUERY_JOB_ID));

        QueryJob finished = queryJob(QUERY_JOB_ID);
        assertThat(finished.getFinishedAt()).as("finished_at").isNotNull();
        assertThat(finished.getQuery()).as("query text").isEmpty();
    }

    @Test
    public void setFinishedAt_should_keepTheQueryText_when_theStatementIsASelect() {
        for (String select : SELECTS) {
            runningQueryJob(QUERY_JOB_ID, select);

            jdbi.useExtension(QueryJobDao.class, dao -> dao.setFinishedAt(TenantId.MANAGEMENT, Instant.now(), QUERY_JOB_ID));

            assertThat(queryJob(QUERY_JOB_ID).getQuery()).as("query text of finished [%s]", select).isEqualTo(select);
            jdbi.useExtension(QueryJobDao.class, dao -> dao.deleteAll(TenantId.MANAGEMENT));
        }
    }

    @Test
    public void setFinishedAt_should_clearTheQueryText_when_theStatementIsNotASelect() {
        for (String statement : NOT_SELECTS) {
            runningQueryJob(QUERY_JOB_ID, statement);

            jdbi.useExtension(QueryJobDao.class, dao -> dao.setFinishedAt(TenantId.MANAGEMENT, Instant.now(), QUERY_JOB_ID));

            assertThat(queryJob(QUERY_JOB_ID).getQuery()).as("query text of finished [%s]", statement).isEmpty();
            jdbi.useExtension(QueryJobDao.class, dao -> dao.deleteAll(TenantId.MANAGEMENT));
        }
    }

    @Test
    public void setQueryFinishedAndLastActivityTime_should_keepTheQueryText_when_theStatementIsASelect() {
        String select = SELECTS.getFirst();
        runningQueryJob(QUERY_JOB_ID, select);

        jdbi.useExtension(QueryJobDao.class, dao -> dao.setQueryFinishedAndLastActivityTime(TenantId.MANAGEMENT, QUERY_JOB_ID));

        assertThat(queryJob(QUERY_JOB_ID).getQuery()).as("query text").isEqualTo(select);
    }

    @Test
    public void setFinishedAt_shouldNot_clearTheQueryTextOfAnotherQueryJob() {
        runningQueryJob(QUERY_JOB_ID);
        runningQueryJob(OTHER_QUERY_JOB_ID);

        jdbi.useExtension(QueryJobDao.class, dao -> dao.setFinishedAt(TenantId.MANAGEMENT, Instant.now(), QUERY_JOB_ID));

        assertThat(queryJob(OTHER_QUERY_JOB_ID).getQuery()).as("query text of the job still running").isEqualTo(QUERY);
    }

    @Test
    public void setLastActivityAt_shouldNot_clearTheQueryText() {
        runningQueryJob(QUERY_JOB_ID);

        jdbi.useExtension(QueryJobDao.class, dao -> dao.setLastActivityAt(TenantId.MANAGEMENT, Instant.now(), QUERY_JOB_ID));

        assertThat(queryJob(QUERY_JOB_ID).getQuery()).as("query text of a job between pages").isEqualTo(QUERY);
    }
}
