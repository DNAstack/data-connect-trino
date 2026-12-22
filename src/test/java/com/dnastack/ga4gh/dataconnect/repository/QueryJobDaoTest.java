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

import static io.zonky.test.db.AutoConfigureEmbeddedDatabase.DatabaseProvider.EMBEDDED;
import static io.zonky.test.db.AutoConfigureEmbeddedDatabase.RefreshMode.AFTER_EACH_TEST_METHOD;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Covers the statements that record a query job as finished. A finished query job no longer needs its SQL text,
 * which can hold literal values from the caller's data, so these statements clear it.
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
    private static final String QUERY = "SELECT * FROM t WHERE diagnosis = 'example-value'";

    @Autowired
    private Jdbi jdbi;

    private void runningQueryJob(String queryJobId) {
        Instant now = Instant.now();
        jdbi.useExtension(QueryJobDao.class, dao -> dao.create(QueryJob.builder()
                .id(queryJobId)
                .tenantId(TenantId.MANAGEMENT.getValue())
                .query(QUERY)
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
