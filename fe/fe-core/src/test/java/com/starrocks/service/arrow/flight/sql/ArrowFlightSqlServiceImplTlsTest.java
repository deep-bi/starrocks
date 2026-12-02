// Copyright 2021-present StarRocks, Inc. All rights reserved.
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//     https://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

package com.starrocks.service.arrow.flight.sql;

import com.starrocks.common.Config;
import com.starrocks.service.arrow.flight.sql.session.ArrowFlightSqlSessionManager;
import org.apache.arrow.flight.FlightClient;
import org.apache.arrow.flight.FlightRuntimeException;
import org.apache.arrow.flight.FlightServer;
import org.apache.arrow.flight.Location;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

import static com.starrocks.service.arrow.flight.sql.ArrowFlightTestSupport.ping;
import static com.starrocks.service.arrow.flight.sql.ArrowFlightTestSupport.startPingServer;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * The TLS settings of the FE apply to the connections it opens to other FEs. The ones to a BE use TLS only with
 * arrow_flight_be_ssl_enable.
 */
public class ArrowFlightSqlServiceImplTlsTest {

    @TempDir
    Path tempDir;

    private BufferAllocator allocator;

    @BeforeEach
    public void setUp() {
        allocator = new RootAllocator();
    }

    @AfterEach
    public void tearDown() {
        Config.arrow_flight_be_ssl_enable = false;
        Config.arrow_flight_ssl_cert_file = "";
        Config.arrow_flight_ssl_key_file = "";
        Config.arrow_flight_ssl_ca_cert_file = "";
        allocator.close();
    }

    @Test
    public void testOnlyFePeersUseTls() throws Exception {
        ArrowFlightTestSupport.PemFiles pem = ArrowFlightTestSupport.generateSelfSignedCertificate(tempDir, "fe");
        ArrowFlightSqlTlsConfig tls = new ArrowFlightSqlTlsConfig(
                pem.cert.toString(), pem.key.toString(), pem.cert.toString(), false);
        ArrowFlightSqlServiceImpl service = new ArrowFlightSqlServiceImpl(
                mock(ArrowFlightSqlSessionManager.class), Location.forGrpcTls("localhost", 1234), tls);

        try (FlightServer fe = startPingServer(allocator, tls);
                FlightServer be = startPingServer(allocator, null)) {
            try (FlightClient toFe = service.createClient("localhost", fe.getPort(), true)) {
                assertEquals("pong", ping(toFe));
            }
            try (FlightClient toBe = service.createClient("localhost", be.getPort(), false)) {
                assertEquals("pong", ping(toBe));
            }
            // a BE is reached over plaintext while arrow_flight_be_ssl_enable is off, even if the FEs use TLS
            try (FlightClient plaintext = service.createClient("localhost", fe.getPort(), false)) {
                assertThrows(FlightRuntimeException.class, () -> ping(plaintext));
            }
        } finally {
            service.close();
        }
    }

    @Test
    public void testPeersArePlaintextWithoutTls() throws Exception {
        ArrowFlightSqlServiceImpl service = new ArrowFlightSqlServiceImpl(
                mock(ArrowFlightSqlSessionManager.class), Location.forGrpcInsecure("localhost", 1234));

        try (FlightServer fe = startPingServer(allocator, null);
                FlightClient toFe = service.createClient("localhost", fe.getPort(), true)) {
            assertEquals("pong", ping(toFe));
        } finally {
            service.close();
        }
    }

    // Without a CA file, the FEs trust the certificates in the certificate file of this FE
    @Test
    public void testFesTrustTheirCertificateFileWithoutCaFile() throws Exception {
        ArrowFlightTestSupport.PemFiles pem = ArrowFlightTestSupport.generateSelfSignedCertificate(tempDir, "fe");
        ArrowFlightSqlTlsConfig tls = new ArrowFlightSqlTlsConfig(pem.cert.toString(), pem.key.toString(), "", false);
        ArrowFlightSqlServiceImpl service = new ArrowFlightSqlServiceImpl(
                mock(ArrowFlightSqlSessionManager.class), Location.forGrpcTls("localhost", 1234), tls);

        try (FlightServer fe = startPingServer(allocator, tls);
                FlightClient toFe = service.createClient("localhost", fe.getPort(), true)) {
            assertEquals("pong", ping(toFe));
        } finally {
            service.close();
        }
    }

    // arrow_flight_be_ssl_enable works while the FEs use no TLS
    @Test
    public void testBePeersUseTls() throws Exception {
        ArrowFlightTestSupport.PemFiles bePem = ArrowFlightTestSupport.generateSelfSignedCertificate(tempDir, "be");
        ArrowFlightTestSupport.PemFiles otherPem = ArrowFlightTestSupport.generateSelfSignedCertificate(tempDir, "other");
        ArrowFlightSqlTlsConfig beTls = new ArrowFlightSqlTlsConfig(
                bePem.cert.toString(), bePem.key.toString(), "", false);
        ArrowFlightSqlServiceImpl service = new ArrowFlightSqlServiceImpl(
                mock(ArrowFlightSqlSessionManager.class), Location.forGrpcInsecure("localhost", 1234));
        Config.arrow_flight_be_ssl_enable = true;

        try (FlightServer fe = startPingServer(allocator, null);
                FlightServer be = startPingServer(allocator, beTls)) {
            try (FlightClient toFe = service.createClient("localhost", fe.getPort(), true)) {
                assertEquals("pong", ping(toFe));
            }

            // without a CA file, the certificate file of the FE holds the certificates to trust
            Config.arrow_flight_ssl_cert_file = bePem.cert.toString();
            try (FlightClient toBe = service.createClient("localhost", be.getPort(), false)) {
                assertEquals("pong", ping(toBe));
            }

            // the CA file goes first
            Config.arrow_flight_ssl_ca_cert_file = otherPem.cert.toString();
            try (FlightClient untrusting = service.createClient("localhost", be.getPort(), false)) {
                assertThrows(FlightRuntimeException.class, () -> ping(untrusting));
            }
            Config.arrow_flight_ssl_cert_file = otherPem.cert.toString();
            Config.arrow_flight_ssl_ca_cert_file = bePem.cert.toString();
            try (FlightClient toBe = service.createClient("localhost", be.getPort(), false)) {
                assertEquals("pong", ping(toBe));
            }
        } finally {
            service.close();
        }
    }

    // A client made for an FE must not serve a BE at the same address, also if both use TLS
    @Test
    public void testFeAndBeClientsDoNotShareAKey() throws Exception {
        ArrowFlightTestSupport.PemFiles pem = ArrowFlightTestSupport.generateSelfSignedCertificate(tempDir, "fe");
        ArrowFlightSqlTlsConfig tls = new ArrowFlightSqlTlsConfig(pem.cert.toString(), pem.key.toString(), "", false);
        ArrowFlightSqlServiceImpl service = new ArrowFlightSqlServiceImpl(
                mock(ArrowFlightSqlSessionManager.class), Location.forGrpcTls("localhost", 1234), tls);
        try {
            assertNotEquals(service.clientKey("host", 9400, true), service.clientKey("host", 9400, false));
            Config.arrow_flight_be_ssl_enable = true;
            assertNotEquals(service.clientKey("host", 9400, true), service.clientKey("host", 9400, false));
        } finally {
            service.close();
        }
    }

    // A BE with arrow_flight_ssl_require_client_auth = true accepts this FE only if the FE presents its certificate
    @Test
    public void testClientCertificateForBe() throws Exception {
        ArrowFlightTestSupport.PemFiles pem = ArrowFlightTestSupport.generateSelfSignedCertificate(tempDir, "node");
        ArrowFlightSqlTlsConfig mutual = new ArrowFlightSqlTlsConfig(
                pem.cert.toString(), pem.key.toString(), pem.cert.toString(), true);
        Config.arrow_flight_ssl_cert_file = pem.cert.toString();
        Config.arrow_flight_ssl_key_file = pem.key.toString();

        try (FlightServer be = startPingServer(allocator, mutual)) {
            assertNull(ArrowFlightSqlBackendTls.clientCertificateProblem());
            try (FlightClient client = ArrowFlightSqlBackendTls.newClient(allocator, "localhost", be.getPort())) {
                assertEquals("pong", ping(client));
            }

            // the key may be in PKCS#1 too, as for the server of the FE
            Config.arrow_flight_ssl_key_file =
                    ArrowFlightTestSupport.writePkcs1Key(pem, tempDir.resolve("pkcs1.key")).toString();
            assertNull(ArrowFlightSqlBackendTls.clientCertificateProblem());
            try (FlightClient client = ArrowFlightSqlBackendTls.newClient(allocator, "localhost", be.getPort())) {
                assertEquals("pong", ping(client));
            }

            // without a key the FE starts, and connects without a client certificate
            Config.arrow_flight_ssl_key_file = "";
            assertNotNull(ArrowFlightSqlBackendTls.clientCertificateProblem());
            assertDoesNotThrow(ArrowFlightSqlBackendTls::checkConfig);
            try (FlightClient client = ArrowFlightSqlBackendTls.newClient(allocator, "localhost", be.getPort())) {
                assertThrows(FlightRuntimeException.class, () -> ping(client));
            }
        }
    }

    // A key that does not load with the certificate file as its chain counts as no key, so a BE that requires no client
    // certificate still accepts the FE
    @Test
    public void testUnloadableClientCertificateCountsAsNoKey() throws Exception {
        ArrowFlightTestSupport.PemFiles pem = ArrowFlightTestSupport.generateSelfSignedCertificate(tempDir, "node");
        ArrowFlightTestSupport.PemFiles other = ArrowFlightTestSupport.generateSelfSignedCertificate(tempDir, "other");
        // the FE trusts the BE's certificate in this file, but the file is not a chain: an unrelated certificate follows
        Path invalidChain = tempDir.resolve("invalid-chain.pem");
        Files.writeString(invalidChain, Files.readString(pem.cert) + Files.readString(other.cert));
        Config.arrow_flight_ssl_cert_file = invalidChain.toString();
        Config.arrow_flight_ssl_key_file = pem.key.toString();

        String problem = ArrowFlightSqlBackendTls.clientCertificateProblem();
        assertNotNull(problem);
        assertTrue(problem.contains("does not load"), problem);
        try (FlightServer be = startPingServer(allocator,
                new ArrowFlightSqlTlsConfig(pem.cert.toString(), pem.key.toString(), "", false));
                FlightClient client = ArrowFlightSqlBackendTls.newClient(allocator, "localhost", be.getPort())) {
            assertEquals("pong", ping(client));
        }
    }

    // The files are read for every new connection, so the FE needs no restart after they are replaced
    @Test
    public void testReplacedFilesAreUsedForNewConnections() throws Exception {
        ArrowFlightTestSupport.PemFiles oldPem = ArrowFlightTestSupport.generateSelfSignedCertificate(tempDir, "old");
        ArrowFlightTestSupport.PemFiles newPem = ArrowFlightTestSupport.generateSelfSignedCertificate(tempDir, "new");
        Path trusted = tempDir.resolve("trusted.crt");
        Files.copy(oldPem.cert, trusted);
        Config.arrow_flight_ssl_cert_file = trusted.toString();

        try (FlightServer be = startPingServer(allocator,
                new ArrowFlightSqlTlsConfig(newPem.cert.toString(), newPem.key.toString(), "", false))) {
            try (FlightClient client = ArrowFlightSqlBackendTls.newClient(allocator, "localhost", be.getPort())) {
                assertThrows(FlightRuntimeException.class, () -> ping(client));
            }
            Files.copy(newPem.cert, trusted, StandardCopyOption.REPLACE_EXISTING);
            try (FlightClient client = ArrowFlightSqlBackendTls.newClient(allocator, "localhost", be.getPort())) {
                assertEquals("pong", ping(client));
            }
        }
    }
}
