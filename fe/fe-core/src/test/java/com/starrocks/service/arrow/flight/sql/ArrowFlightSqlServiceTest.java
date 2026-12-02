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
import mockit.Expectations;
import mockit.Mock;
import mockit.MockUp;
import mockit.Mocked;
import org.apache.arrow.flight.ActionType;
import org.apache.arrow.flight.FlightClient;
import org.apache.arrow.flight.FlightProducer;
import org.apache.arrow.flight.FlightRuntimeException;
import org.apache.arrow.flight.FlightServer;
import org.apache.arrow.flight.Location;
import org.apache.arrow.flight.NoOpFlightProducer;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.cert.X509CertificateHolder;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.SecureRandom;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.Date;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class ArrowFlightSqlServiceTest {

    @AfterEach
    public void resetTlsConfig() {
        Config.arrow_flight_ssl_enable = false;
        Config.arrow_flight_ssl_certificate_path = "";
        Config.arrow_flight_ssl_private_key_path = "";
        Config.arrow_flight_be_ssl_enable = false;
    }

    @Test
    public void testDisable() {
        ArrowFlightSqlService service = new ArrowFlightSqlService(-1);
        service.start();
        service.stop();
    }

    /**
     * Mock {@link FlightServer.Builder#build()}.
     */
    @Test
    public void testEnable(@Mocked FlightServer server) throws IOException, InterruptedException {
        new MockUp<FlightServer.Builder>() {
            @Mock
            public FlightServer build() {
                return server;
            }
        };

        new Expectations() {
            {
                server.start();
                result = server;
                times = 1;
            }

            {
                server.shutdown();
                times = 1;
            }

            {
                server.awaitTermination();
                times = 1;
            }

            {
                server.awaitTermination(anyLong, TimeUnit.SECONDS);
                result = true;
                times = 1;
            }
        };

        ArrowFlightSqlService service = new ArrowFlightSqlService(1234);
        service.start();
        service.stop();
    }

    @Test
    public void testEnableTls(@Mocked FlightServer server, @TempDir File dir) throws Exception {
        new MockUp<FlightServer.Builder>() {
            @Mock
            public FlightServer build() {
                return server;
            }
        };

        new Expectations() {
            {
                server.start();
                result = server;
                times = 1;
            }

            {
                server.shutdown();
                times = 1;
            }

            {
                server.awaitTermination();
            }

            {
                server.awaitTermination(anyLong, TimeUnit.SECONDS);
                result = true;
                times = 1;
            }
        };

        configureTls(dir);
        ArrowFlightSqlService service = new ArrowFlightSqlService(1234);
        service.start();
        service.stop();
    }

    @Test
    public void testEnableTlsMissingCertFilesThrows() {
        Config.arrow_flight_ssl_enable = true;
        Config.arrow_flight_ssl_certificate_path = "/nonexistent/cert.pem";
        Config.arrow_flight_ssl_private_key_path = "/nonexistent/key.pem";

        assertThrows(IllegalArgumentException.class, () -> new ArrowFlightSqlService(1234));
    }

    @Test
    public void testBeSslEnableWithMissingCertThrows() {
        Config.arrow_flight_be_ssl_enable = true;
        Config.arrow_flight_ssl_certificate_path = "/nonexistent/cert.pem";
        assertThrows(IllegalArgumentException.class, () -> new ArrowFlightSqlService(1234));
    }

    @Test
    public void testBeSslWithoutClientKeyStarts(@Mocked FlightServer server, @TempDir File dir) throws Exception {
        new MockUp<FlightServer.Builder>() {
            @Mock
            public FlightServer build() {
                return server;
            }
        };
        configureTls(dir);
        Config.arrow_flight_ssl_enable = false;
        Config.arrow_flight_be_ssl_enable = true;
        Config.arrow_flight_ssl_private_key_path = "";

        assertNotNull(ArrowFlightSqlServiceImpl.clientCertificateProblem());
        assertDoesNotThrow(() -> new ArrowFlightSqlService(1234));
    }

    /**
     * A server that requires client certificates, as a BE/CN with arrow_flight_ssl_require_client_auth = true
     * does, accepts the FE client only when the FE presents its certificate. The FE offers it to BE/CN only.
     */
    @Test
    public void testClientCertificateForMutualTls(@TempDir File dir) throws Exception {
        configureTls(dir);
        File cert = new File(Config.arrow_flight_ssl_certificate_path);
        File key = new File(Config.arrow_flight_ssl_private_key_path);
        ArrowFlightSqlServiceImpl impl =
                new ArrowFlightSqlServiceImpl(null, Location.forGrpcInsecure("localhost", 1234));

        // localhost matches the certificate's CN, so only the client certificate differs between the calls.
        try (BufferAllocator allocator = new RootAllocator();
                FlightServer server = FlightServer.builder(allocator, Location.forGrpcTls("localhost", 0),
                                listActionsProducer())
                        .useTls(cert, key)
                        .useMTlsClientVerification(cert)
                        .build()
                        .start()) {
            assertNull(ArrowFlightSqlServiceImpl.clientCertificateProblem());
            try (FlightClient client = impl.buildFlightClient("localhost", server.getPort(), true, true)) {
                assertDoesNotThrow(() -> client.listActions().forEach(action -> { }));
            }

            // A client for an FE peer offers no certificate, even with a usable key.
            try (FlightClient client = impl.buildFlightClient("localhost", server.getPort(), true, false)) {
                assertThrows(FlightRuntimeException.class, () -> client.listActions().forEach(action -> { }));
            }

            Config.arrow_flight_ssl_private_key_path = "";
            assertNotNull(ArrowFlightSqlServiceImpl.clientCertificateProblem());
            try (FlightClient client = impl.buildFlightClient("localhost", server.getPort(), true, true)) {
                assertThrows(FlightRuntimeException.class, () -> client.listActions().forEach(action -> { }));
            }
        }
    }

    /**
     * A key that does not load with the certificate file as its chain counts as no key: the FE connects without a
     * client certificate, so a server that does not require one, such as a BE/CN without mTLS, still accepts it.
     */
    @Test
    public void testUnloadableClientCertificateCountsAsNoKey(@TempDir File dir) throws Exception {
        configureTls(dir);
        File cert = new File(Config.arrow_flight_ssl_certificate_path);
        File key = new File(Config.arrow_flight_ssl_private_key_path);
        // The FE still trusts this file, but it is not a chain for the key: an unrelated certificate follows.
        File other = new File(dir, "other.pem");
        writePem("CERTIFICATE", selfSigned(newKeyPair(), "CN=other").getEncoded(), other);
        File invalidChain = new File(dir, "invalid-chain.pem");
        Files.writeString(invalidChain.toPath(), Files.readString(cert.toPath()) + Files.readString(other.toPath()));
        Config.arrow_flight_ssl_certificate_path = invalidChain.getAbsolutePath();

        String problem = ArrowFlightSqlServiceImpl.clientCertificateProblem();
        assertNotNull(problem);
        assertTrue(problem.contains("does not load"), problem);

        ArrowFlightSqlServiceImpl impl =
                new ArrowFlightSqlServiceImpl(null, Location.forGrpcInsecure("localhost", 1234));
        try (BufferAllocator allocator = new RootAllocator();
                FlightServer server = FlightServer.builder(allocator, Location.forGrpcTls("localhost", 0),
                                listActionsProducer())
                        .useTls(cert, key)
                        .build()
                        .start();
                FlightClient client = impl.buildFlightClient("localhost", server.getPort(), true, true)) {
            assertDoesNotThrow(() -> client.listActions().forEach(action -> { }));
        }
    }

    private static NoOpFlightProducer listActionsProducer() {
        return new NoOpFlightProducer() {
            @Override
            public void listActions(FlightProducer.CallContext context,
                                    FlightProducer.StreamListener<ActionType> listener) {
                listener.onCompleted();
            }
        };
    }

    private static KeyPair newKeyPair() throws Exception {
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048, new SecureRandom());
        return kpg.generateKeyPair();
    }

    private static X509Certificate selfSigned(KeyPair kp, String subjectName) throws Exception {
        X500Name subject = new X500Name(subjectName);
        Instant now = Instant.now();
        Date notBefore = Date.from(now.minus(1, ChronoUnit.MINUTES));
        Date notAfter = Date.from(now.plus(2, ChronoUnit.DAYS));

        JcaX509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(
                subject, new BigInteger(64, new SecureRandom()), notBefore, notAfter, subject, kp.getPublic());
        builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(false));

        ContentSigner signer = new JcaContentSignerBuilder("SHA256withRSA").build(kp.getPrivate());
        X509CertificateHolder holder = builder.build(signer);
        return (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(holder.getEncoded()));
    }

    private static void configureTls(File dir) throws Exception {
        KeyPair kp = newKeyPair();
        X509Certificate cert = selfSigned(kp, "CN=localhost");

        dir.deleteOnExit();
        File certFile = new File(dir, "cert.pem");
        File keyFile = new File(dir, "key.pem");
        writePem("CERTIFICATE", cert.getEncoded(), certFile);
        writePem("PRIVATE KEY", kp.getPrivate().getEncoded(), keyFile);

        Config.arrow_flight_ssl_enable = true;
        Config.arrow_flight_ssl_certificate_path = certFile.getAbsolutePath();
        Config.arrow_flight_ssl_private_key_path = keyFile.getAbsolutePath();
    }

    private static void writePem(String type, byte[] der, File file) throws IOException {
        file.deleteOnExit();
        String base64 = Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(der);
        String content = "-----BEGIN " + type + "-----\n" + base64 + "\n-----END " + type + "-----\n";
        try (Writer writer = new OutputStreamWriter(new FileOutputStream(file), StandardCharsets.US_ASCII)) {
            writer.write(content);
        }
    }
}
