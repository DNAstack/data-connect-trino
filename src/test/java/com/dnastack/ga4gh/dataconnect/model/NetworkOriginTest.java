package com.dnastack.ga4gh.dataconnect.model;

import org.junit.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class NetworkOriginTest {

    @Test
    public void fromHeader_should_nameThePrivateNetwork_when_theHeaderNamesOne() {
        assertThat(NetworkOrigin.fromHeader("tre-1")).isEqualTo(new NetworkOrigin.PrivateNetwork("tre-1"));
    }

    @Test
    public void fromHeader_should_nameNoPrivateNetwork_when_theHeaderIsPublicBlankOrAbsent() {
        assertThat(NetworkOrigin.fromHeader("public")).isEqualTo(NetworkOrigin.NO_PRIVATE_NETWORK);
        assertThat(NetworkOrigin.fromHeader(" ")).isEqualTo(NetworkOrigin.NO_PRIVATE_NETWORK);
        assertThat(NetworkOrigin.fromHeader(null)).isEqualTo(NetworkOrigin.NO_PRIVATE_NETWORK);
    }

    @Test
    public void privateNetwork_should_refuseThePublicInternetsName() {
        assertThatThrownBy(() -> new NetworkOrigin.PrivateNetwork("public")).isInstanceOf(IllegalArgumentException.class);
    }
}
