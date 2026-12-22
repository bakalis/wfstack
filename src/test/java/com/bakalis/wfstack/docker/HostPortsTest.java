package com.bakalis.wfstack.docker;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.InetAddress;
import java.net.ServerSocket;
import org.junit.jupiter.api.Test;

class HostPortsTest {
  @Test
  void findsListenersOnEveryAddressAndOnLoopbackOnly() throws Exception {
    int port;
    try (var everywhere = new ServerSocket(0);
        var loopback = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      port = everywhere.getLocalPort();
      assertThat(HostPorts.isFree(port)).isFalse();
      assertThat(HostPorts.isFree(loopback.getLocalPort())).isFalse();
    }
    assertThat(HostPorts.isFree(port)).isTrue();
  }
}
