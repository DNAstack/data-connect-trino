package com.dnastack.ga4gh.dataconnect.model;

import com.dnastack.ga4gh.dataconnect.adapter.trino.exception.MalformedNetworkOriginException;
import org.junit.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class NetworkOriginTest {

    @Test
    public void fromHeader_should_nameThePrivateNetwork_when_theHeaderNamesOne() {
        assertThat(NetworkOrigin.fromHeader("tre-1")).isEqualTo(new NetworkOrigin.PrivateNetwork("tre-1"));
    }

    @Test
    public void fromHeader_should_ignoreSurroundingWhitespace() {
        assertThat(NetworkOrigin.fromHeader(" tre-1 ")).isEqualTo(new NetworkOrigin.PrivateNetwork("tre-1"));
        assertThat(NetworkOrigin.fromHeader(" public ")).isEqualTo(NetworkOrigin.NO_PRIVATE_NETWORK);
    }

    @Test
    public void fromHeader_should_nameNoPrivateNetwork_when_theHeaderIsPublicOrAbsent() {
        assertThat(NetworkOrigin.fromHeader("public")).isEqualTo(NetworkOrigin.NO_PRIVATE_NETWORK);
        assertThat(NetworkOrigin.fromHeader(null)).isEqualTo(NetworkOrigin.NO_PRIVATE_NETWORK);
    }

    @Test
    public void fromHeader_should_refuseAValueThatIsNotANetworkId() {
        for (String malformed : new String[]{"", " ", "TRE-1", "-tre", "tre-", "tre-1,tre-2", "tre 1", "a".repeat(48)}) {
            assertThatThrownBy(() -> NetworkOrigin.fromHeader(malformed))
                    .as("the header value [%s]", malformed)
                    .isInstanceOf(MalformedNetworkOriginException.class);
        }
    }

    @Test
    public void fromHeader_should_acceptTheLongestNetworkId() {
        assertThat(NetworkOrigin.fromHeader("a".repeat(47))).isEqualTo(new NetworkOrigin.PrivateNetwork("a".repeat(47)));
    }

    @Test
    public void privateNetwork_should_refuseThePublicInternetsName() {
        assertThatThrownBy(() -> new NetworkOrigin.PrivateNetwork("public")).isInstanceOf(IllegalArgumentException.class);
    }
}
