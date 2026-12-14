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

package com.starrocks.mysql;

import com.starrocks.authentication.AccessControlContext;
import com.starrocks.authentication.AuthCredentials;
import com.starrocks.authentication.AuthenticationException;
import com.starrocks.authentication.AuthenticationHandler;
import com.starrocks.authentication.AuthenticationMgr;
import com.starrocks.authentication.LDAPAuthProvider;
import com.starrocks.authentication.SecurityIntegration;
import com.starrocks.authentication.SimpleLDAPSecurityIntegration;
import com.starrocks.authorization.AccessDeniedException;
import com.starrocks.authorization.AuthorizationMgr;
import com.starrocks.authorization.MockedLocalMetaStore;
import com.starrocks.authorization.RBACMockedMetadataMgr;
import com.starrocks.catalog.UserIdentity;
import com.starrocks.common.Config;
import com.starrocks.common.ErrorCode;
import com.starrocks.mysql.privilege.AuthPlugin;
import com.starrocks.qe.ConnectContext;
import com.starrocks.qe.ConnectProcessor;
import com.starrocks.qe.ConnectScheduler;
import com.starrocks.qe.QueryState;
import com.starrocks.server.GlobalStateMgr;
import com.starrocks.service.ExecuteEnv;
import com.starrocks.sql.analyzer.Analyzer;
import com.starrocks.sql.analyzer.Authorizer;
import com.starrocks.sql.ast.CreateUserStmt;
import com.starrocks.sql.parser.SqlParser;
import com.starrocks.utframe.UtFrameUtils;
import mockit.Mock;
import mockit.MockUp;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;


/**
 * Test cases for MysqlProto.changeUser function
 * This test covers various scenarios including successful user changes,
 * authentication failures, database switching, and error recovery.
 */
public class MysqlProtoChangeUserTest {
    private static final String LDAP_SECURITY_INTEGRATION = "ldap_corp";
    // the directory behind the security integration: user -> its only group, the password is "<user>_password"
    private static final Map<String, String> DIRECTORY = Map.of("alice", "analysts", "bob", "guests", "carol", "analysts");
    // roles granted to the directory groups
    private static final Map<String, Long> GROUP_ROLES = Map.of("analysts", 9001L, "guests", 9002L);

    @BeforeAll
    public static void setUpPersistJournal() throws Exception {
        // Real EditLog on an auto-committing pseudo journal (shields BDB): journal writes complete so the
        // WALApplier.apply() inside logJsonObject() still runs and the DDL takes effect in memory.
        UtFrameUtils.setUpForPersistTest();
    }

    @AfterAll
    public static void tearDownPersistJournal() {
        UtFrameUtils.tearDownForPersisTest();
    }

    private ConnectContext context;
    private AuthenticationMgr authMgr;
    private AuthenticationMgr savedAuthenticationMgr;
    private String[] savedAuthenticationChain;
    // what the connection sent, and the packet it reads next
    private final List<byte[]> sentPackets = new ArrayList<>();
    private ByteBuffer packetToRead;
    // runs once while a switch maps the new user's groups to roles, after authentication named that user on the session
    private Runnable whileSwitching;

    @BeforeEach
    public void setUp() throws Exception {
        savedAuthenticationMgr = GlobalStateMgr.getCurrentState().getAuthenticationMgr();
        savedAuthenticationChain = Config.authentication_chain;
        AuthenticationHandler.invalidateRejectedCredentialCache();
        
        // Initialize test context
        context = UtFrameUtils.initCtxForNewPrivilege(UserIdentity.ROOT);
        context.setQualifiedUser("root");
        context.setCurrentUserIdentity(UserIdentity.ROOT);
        context.setDatabase("test_db");
        context.setCapability(MysqlCapability.DEFAULT_CAPABILITY);
        
        // Mock MysqlChannel
        new MockUp<MysqlChannel>() {
            @Mock
            public void sendAndFlush(ByteBuffer packet) throws IOException {
                byte[] bytes = new byte[packet.remaining()];
                packet.duplicate().get(bytes);
                sentPackets.add(bytes);
            }

            @Mock
            public ByteBuffer fetchOnePacket() {
                return packetToRead;
            }
            
            @Mock
            public String getRemoteIp() {
                return "127.0.0.1";
            }
        };
        
        // Initialize authentication manager
        authMgr = new AuthenticationMgr();
        GlobalStateMgr.getCurrentState().setAuthenticationMgr(authMgr);
        
        // Create test users
        createTestUsers();
    }

    @AfterEach
    public void tearDown() {
        Config.authentication_chain = savedAuthenticationChain;
        GlobalStateMgr.getCurrentState().setAuthenticationMgr(savedAuthenticationMgr);
        AuthenticationHandler.invalidateRejectedCredentialCache();
    }

    private void createTestUsers() throws Exception {
        // Create user1 with password
        CreateUserStmt createUser1 = (CreateUserStmt) SqlParser
                .parse("create user user1 identified with mysql_native_password by 'password1'", 32).get(0);
        Analyzer.analyze(createUser1, context);
        authMgr.createUser(createUser1);
        
        // Create user2 with password
        CreateUserStmt createUser2 = (CreateUserStmt) SqlParser
                .parse("create user user2 identified with mysql_native_password by 'password2'", 32).get(0);
        Analyzer.analyze(createUser2, context);
        authMgr.createUser(createUser2);
        
        // Create user3 with empty password
        CreateUserStmt createUser3 = (CreateUserStmt) SqlParser
                .parse("create user user3 identified with mysql_native_password by ''", 32).get(0);
        Analyzer.analyze(createUser3, context);
        authMgr.createUser(createUser3);
    }

    /**
     * Test change user with invalid packet format
     */
    @Test
    public void testChangeUserInvalidPacket() throws IOException {
        // Create invalid packet (wrong command code)
        ByteBuffer invalidPacket = ByteBuffer.allocate(10);
        invalidPacket.put((byte) 0x01); // Wrong command code
        invalidPacket.put("test".getBytes(StandardCharsets.UTF_8));
        invalidPacket.flip();
        
        // Execute change user
        boolean result = MysqlProto.changeUser(context, invalidPacket);
        
        // Verify failure
        Assertions.assertFalse(result, "Change user should fail with invalid packet");
    }

    /**
     * Test change user with authentication failure
     */
    @Test
    public void testChangeUserAuthenticationFailure() throws IOException {
        // Create change user packet with wrong password
        ByteBuffer changeUserPacket = createChangeUserPacket("user1", "wrong_password", "new_db");
        Map<String, Object> previousLogin = loginState(context);
        
        // Execute change user
        boolean result = MysqlProto.changeUser(context, changeUserPacket);
        
        // Verify failure and rollback
        Assertions.assertFalse(result, "Change user should fail with wrong password");
        assertStateError(ErrorCode.ERR_AUTHENTICATION_FAIL);
        Assertions.assertEquals(previousLogin, loginState(context));
    }

    /**
     * Test change user with non-existent user
     */
    @Test
    public void testChangeUserNonExistentUser() throws IOException {
        // Create change user packet for non-existent user
        ByteBuffer changeUserPacket = createChangeUserPacket("nonexistent", "password", "new_db");
        Map<String, Object> previousLogin = loginState(context);
        
        // Execute change user
        boolean result = MysqlProto.changeUser(context, changeUserPacket);
        
        // Verify failure and rollback
        Assertions.assertFalse(result, "Change user should fail for non-existent user");
        assertStateError(ErrorCode.ERR_AUTHENTICATION_FAIL);
        Assertions.assertEquals(previousLogin, loginState(context));
    }

    /**
     * Test change user with database switching failure
     */
    @Test
    public void testChangeUserDatabaseSwitchFailure() throws IOException {
        // Create change user packet with non-existent database
        ByteBuffer changeUserPacket = createChangeUserPacket("user1", "password1", "nonexistent_db");
        
        // Mock ConnectScheduler to return success
        new MockUp<ConnectScheduler>() {
            @Mock
            public com.starrocks.common.Pair<Boolean, String> onUserChanged(
                    ConnectContext context, String previousUser, String newUser) {
                return new com.starrocks.common.Pair<>(true, "");
            }
        };
        
        // Mock ExecuteEnv
        new MockUp<ExecuteEnv>() {
            @Mock
            public ConnectScheduler getScheduler() {
                return new ConnectScheduler(1000);
            }
        };
        
        // Save original user info for verification
        String originalUser = context.getQualifiedUser();
        String originalDb = context.getDatabase();
        UserIdentity originalUserIdentity = context.getCurrentUserIdentity();
        
        // Execute change user
        boolean result = MysqlProto.changeUser(context, changeUserPacket);
        
        // Verify failure and rollback
        Assertions.assertFalse(result, "Change user should fail when database switch fails");
        Assertions.assertEquals(originalUser, context.getQualifiedUser());
        Assertions.assertEquals(originalDb, context.getDatabase());
        Assertions.assertEquals(originalUserIdentity, context.getCurrentUserIdentity());
    }

    /**
     * Test change user with ConnectScheduler failure
     */
    @Test
    public void testChangeUserSchedulerFailure() throws IOException {
        // Create change user packet without database to avoid database switch failure
        ByteBuffer changeUserPacket = createChangeUserPacket("user1", "password1", null);
        
        // Mock ConnectScheduler to return failure
        new MockUp<ConnectScheduler>() {
            @Mock
            public com.starrocks.common.Pair<Boolean, String> onUserChanged(
                    ConnectContext context, String previousUser, String newUser) {
                return new com.starrocks.common.Pair<>(false, "Too many connections");
            }
        };
        
        // Mock ExecuteEnv
        new MockUp<ExecuteEnv>() {
            @Mock
            public ConnectScheduler getScheduler() {
                return new ConnectScheduler(1000);
            }
        };
        
        // Save original user info for verification
        String originalUser = context.getQualifiedUser();
        String originalDb = context.getDatabase();
        UserIdentity originalUserIdentity = context.getCurrentUserIdentity();
        
        // Execute change user
        boolean result = MysqlProto.changeUser(context, changeUserPacket);
        
        // Verify failure and rollback
        Assertions.assertFalse(result, "Change user should fail when scheduler rejects");
        Assertions.assertEquals(originalUser, context.getQualifiedUser());
        Assertions.assertEquals(originalDb, context.getDatabase());
        Assertions.assertEquals(originalUserIdentity, context.getCurrentUserIdentity());
        Assertions.assertEquals(ErrorCode.ERR_TOO_MANY_USER_CONNECTIONS, context.getState().getErrorCode());
    }

    /**
     * Test change user without database specification
     */
    @Test
    public void testChangeUserWithoutDatabase() throws IOException {
        // Create change user packet without database
        ByteBuffer changeUserPacket = createChangeUserPacket("user1", "password1", null);
        
        // Mock ConnectScheduler to return success
        new MockUp<ConnectScheduler>() {
            @Mock
            public com.starrocks.common.Pair<Boolean, String> onUserChanged(
                    ConnectContext context, String previousUser, String newUser) {
                return new com.starrocks.common.Pair<>(true, "");
            }
        };
        
        // Mock ExecuteEnv
        new MockUp<ExecuteEnv>() {
            @Mock
            public ConnectScheduler getScheduler() {
                return new ConnectScheduler(1000);
            }
        };
        
        // Execute change user
        boolean result = MysqlProto.changeUser(context, changeUserPacket);
        
        // Verify success - database should remain unchanged
        Assertions.assertTrue(result, "Change user should succeed without database change");
        Assertions.assertEquals("user1", context.getQualifiedUser());
        Assertions.assertEquals("test_db", context.getDatabase()); // Should remain original
    }

    /**
     * Test change user with database recovery on ConnectScheduler failure
     * This test verifies that when ConnectScheduler.onUserChanged() fails,
     * the database is properly recovered to its original state.
     */
    @Test
    public void testChangeUserDatabaseRecoveryOnSchedulerFailure() throws IOException {
        // Set up mock database environment similar to UseDbTest
        GlobalStateMgr globalStateMgr = GlobalStateMgr.getCurrentState();
        MockedLocalMetaStore localMetastore = new MockedLocalMetaStore(globalStateMgr, globalStateMgr.getRecycleBin(), null);
        localMetastore.init();
        globalStateMgr.setLocalMetastore(localMetastore);

        RBACMockedMetadataMgr metadataMgr =
                new RBACMockedMetadataMgr(localMetastore, globalStateMgr.getConnectorMgr());
        globalStateMgr.setMetadataMgr(metadataMgr);
        
        // Set up user identity with ROOT privileges
        context.setCurrentUserIdentity(UserIdentity.ROOT);
        context.setCurrentRoleIds(UserIdentity.ROOT);
        
        // Set up initial database state
        String originalDb = "db";
        String newDb = "db1";
        context.setDatabase(originalDb);
        
        // Create change user packet with database change
        ByteBuffer changeUserPacket = createChangeUserPacket("user1", "password1", newDb);
        
        // Mock Authorizer to allow database access
        new MockUp<Authorizer>() {
            @Mock
            public static void checkAnyActionOnOrInDb(ConnectContext context, String catalogName, String dbName) 
                    throws AccessDeniedException {
                // Allow access to all databases for testing
            }
        };
        
        // Mock ConnectScheduler to return failure (simulating user limit reached)
        new MockUp<ConnectScheduler>() {
            @Mock
            public com.starrocks.common.Pair<Boolean, String> onUserChanged(
                    ConnectContext context, String previousUser, String newUser) {
                return new com.starrocks.common.Pair<>(false, "Too many connections");
            }
        };
        
        // Mock ExecuteEnv
        new MockUp<ExecuteEnv>() {
            @Mock
            public ConnectScheduler getScheduler() {
                return new ConnectScheduler(1000);
            }
        };
        
        // Save original user info for verification
        String originalUser = context.getQualifiedUser();
        UserIdentity originalUserIdentity = context.getCurrentUserIdentity();
        
        // Execute change user
        boolean result = MysqlProto.changeUser(context, changeUserPacket);
        
        // Verify failure and database recovery
        Assertions.assertFalse(result, "Change user should fail when scheduler rejects");
        Assertions.assertEquals(originalUser, context.getQualifiedUser(), "User should be reverted");
        Assertions.assertEquals(originalUserIdentity, context.getCurrentUserIdentity(), "User identity should be reverted");
        Assertions.assertEquals(originalDb, context.getDatabase(), "Database should be recovered to original");
        Assertions.assertEquals(ErrorCode.ERR_TOO_MANY_USER_CONNECTIONS, context.getState().getErrorCode());
    }

    /**
     * Test change user with database recovery on database change failure
     * This test verifies that when database change fails, the user identity
     * is properly reverted to its original state.
     */
    @Test
    public void testChangeUserUserRecoveryOnDatabaseChangeFailure() throws IOException {
        // Create change user packet with non-existent database
        ByteBuffer changeUserPacket = createChangeUserPacket("user1", "password1", "nonexistent_db");
        
        // Mock ConnectScheduler to return success (we want to test database failure, not scheduler failure)
        new MockUp<ConnectScheduler>() {
            @Mock
            public com.starrocks.common.Pair<Boolean, String> onUserChanged(
                    ConnectContext context, String previousUser, String newUser) {
                return new com.starrocks.common.Pair<>(true, "");
            }
        };
        
        // Mock ExecuteEnv
        new MockUp<ExecuteEnv>() {
            @Mock
            public ConnectScheduler getScheduler() {
                return new ConnectScheduler(1000);
            }
        };
        
        // Save original user info for verification
        String originalUser = context.getQualifiedUser();
        String originalDb = context.getDatabase();
        UserIdentity originalUserIdentity = context.getCurrentUserIdentity();
        
        // Execute change user
        boolean result = MysqlProto.changeUser(context, changeUserPacket);
        
        // Verify failure and user recovery
        Assertions.assertFalse(result, "Change user should fail when database change fails");
        Assertions.assertEquals(originalUser, context.getQualifiedUser(), "User should be reverted");
        Assertions.assertEquals(originalUserIdentity, context.getCurrentUserIdentity(), "User identity should be reverted");
        Assertions.assertEquals(originalDb, context.getDatabase(), "Database should remain original");
    }

    /**
     * A rejected switch must not keep the groups of the user it switched to: privilege checks derive roles from
     * the session's groups, so the session would keep that user's group roles without being counted against them.
     */
    @Test
    public void testChangeUserSchedulerFailureRestoresGroups() throws IOException {
        ByteBuffer changeUserPacket = createChangeUserPacket("user1", "password1", null);
        mockGroupsOfAuthenticatedUser();

        // for example a role granted to a group of user1 is at its connection limit
        new MockUp<ConnectScheduler>() {
            @Mock
            public com.starrocks.common.Pair<Boolean, String> onUserChanged(
                    ConnectContext context, String previousUser, String newUser) {
                return new com.starrocks.common.Pair<>(false, "Role-based connection limit reached");
            }
        };
        new MockUp<ExecuteEnv>() {
            @Mock
            public ConnectScheduler getScheduler() {
                return new ConnectScheduler(1000);
            }
        };
        Set<String> originalGroups = Set.copyOf(context.getGroups());
        Set<Long> originalRoleIds = context.getCurrentRoleIds();

        Assertions.assertFalse(MysqlProto.changeUser(context, changeUserPacket));
        Assertions.assertEquals(originalGroups, context.getGroups());
        Assertions.assertEquals(originalRoleIds, context.getCurrentRoleIds());
    }

    @Test
    public void testChangeUserDatabaseSwitchFailureRestoresGroups() throws IOException {
        ByteBuffer changeUserPacket = createChangeUserPacket("user1", "password1", "nonexistent_db");
        mockGroupsOfAuthenticatedUser();
        Set<String> originalGroups = Set.copyOf(context.getGroups());

        Assertions.assertFalse(MysqlProto.changeUser(context, changeUserPacket));
        Assertions.assertEquals(originalGroups, context.getGroups());
    }

    // the user that authenticates belongs to a group
    private void mockGroupsOfAuthenticatedUser() {
        new MockUp<AuthenticationHandler>() {
            @Mock
            public static Set<String> resolveGroupsFromProviders(UserIdentity userIdentity, String distinguishedName,
                                                                 List<String> groupProviderList) {
                return new HashSet<>(Set.of("analysts"));
            }
        };
    }

    /**
     * A user that authenticates through a security integration but is in none of its permitted_groups is refused
     * with one ERR packet. The session stays the previous user's, so it is still counted against that user when it
     * closes.
     */
    @Test
    public void testChangeUserRejectedByPermittedGroups() throws Exception {
        ConnectScheduler scheduler = switchToSecurityIntegrationUser();
        Map<String, Object> aliceLogin = loginState(context);

        assertSingleError(runChangeUser("bob", "bob_password", null), ErrorCode.ERR_GROUP_ACCESS_DENY);
        Assertions.assertEquals(aliceLogin, loginState(context));

        scheduler.unregisterConnection(context);
        Assertions.assertEquals(Map.of(), scheduler.getUserConnectionMap());
    }

    /**
     * Every failed COM_CHANGE_USER gets exactly one ERR packet and leaves the login as it was.
     */
    @Test
    public void testFailedChangeUserRepliesOnceAndKeepsTheSession() throws Exception {
        ConnectScheduler scheduler = switchToSecurityIntegrationUser();
        Map<String, Object> aliceLogin = loginState(context);

        byte[] truncated = {(byte) MysqlCommand.COM_CHANGE_USER.getCommandCode()};
        assertSingleError(runCommand(ByteBuffer.wrap(truncated)), ErrorCode.ERR_NOT_SUPPORTED_AUTH_MODE);
        Assertions.assertEquals(aliceLogin, loginState(context));

        assertSingleError(runChangeUser("user1", "wrong_password", null), ErrorCode.ERR_AUTHENTICATION_FAIL);
        Assertions.assertEquals(aliceLogin, loginState(context));

        // carol is let in, but her database does not exist
        assertSingleError(runChangeUser("carol", "carol_password", "nonexistent_db"), ErrorCode.ERR_BAD_DB_ERROR);
        Assertions.assertEquals(aliceLogin, loginState(context));

        // carol is let in, but has no connection left
        new MockUp<ConnectScheduler>() {
            @Mock
            public com.starrocks.common.Pair<Boolean, String> onUserChanged(
                    ConnectContext context, String previousUser, String newUser) {
                return new com.starrocks.common.Pair<>(false, "Too many connections");
            }
        };
        assertSingleError(runChangeUser("carol", "carol_password", null), ErrorCode.ERR_TOO_MANY_USER_CONNECTIONS);
        Assertions.assertEquals(aliceLogin, loginState(context));

        scheduler.unregisterConnection(context);
        Assertions.assertEquals(Map.of(), scheduler.getUserConnectionMap());
    }

    /**
     * A field that runs past the end of the packet, or a NULL length, makes the packet malformed: it gets one ERR
     * packet, and the connection goes on serving its user.
     */
    @Test
    public void testMalformedFieldRepliesOnceAndKeepsTheConnection() throws Exception {
        Map<String, Object> rootLogin = loginState(context);
        byte command = (byte) MysqlCommand.COM_CHANGE_USER.getCommandCode();
        List<byte[]> malformedPackets = List.of(
                // a user name without its terminator
                new byte[] {command, 'b', 'o', 'b'},
                // an auth response that declares more bytes than the packet holds
                new byte[] {command, 'b', 'o', 'b', 0, 20, 'x', 'y', 'z'},
                // an auth response length of 2^31, and the NULL marker
                new byte[] {command, 'b', 'o', 'b', 0, (byte) 0xfe, 0, 0, 0, (byte) 0x80, 0, 0, 0, 0},
                new byte[] {command, 'b', 'o', 'b', 0, (byte) 0xfb});
        byte[] ping = {(byte) MysqlCommand.COM_PING.getCommandCode()};
        for (byte[] packet : malformedPackets) {
            assertSingleError(runCommand(ByteBuffer.wrap(packet)), ErrorCode.ERR_NOT_SUPPORTED_AUTH_MODE);
            Assertions.assertEquals(rootLogin, loginState(context));

            List<byte[]> replies = runCommand(ByteBuffer.wrap(ping));
            Assertions.assertEquals(1, replies.size());
            Assertions.assertEquals((byte) 0x00, replies.get(0)[0], "OK packet");
        }
    }

    /**
     * The length of the auth response is read as a length-encoded integer, as earlier releases read it, so a response
     * of more than 250 bytes framed that way authenticates. Up to 250 bytes, this form and the one-byte length that
     * MySQL clients send are the same.
     */
    @Test
    public void testLengthEncodedAuthResponseOver250BytesAuthenticates() throws Exception {
        int[] lengths = {251, 256, 1000};
        for (int length : lengths) {
            CreateUserStmt createUser = (CreateUserStmt) SqlParser.parse("create user lenenc_" + length
                    + " identified with mysql_native_password by '" + "p".repeat(length) + "'", 32).get(0);
            Analyzer.analyze(createUser, context);
            authMgr.createUser(createUser);
        }
        ConnectScheduler scheduler = new ConnectScheduler(1000);
        new MockUp<ExecuteEnv>() {
            @Mock
            public ConnectScheduler getScheduler() {
                return scheduler;
            }
        };
        context.setConnectionId(1);
        Assertions.assertTrue(scheduler.registerConnection(context).first);

        for (int length : lengths) {
            MysqlSerializer serializer = MysqlSerializer.newInstance();
            serializer.writeInt1(MysqlCommand.COM_CHANGE_USER.getCommandCode());
            serializer.writeNulTerminateString("lenenc_" + length);
            serializer.writeVInt(length);
            serializer.writeBytes("p".repeat(length).getBytes(StandardCharsets.UTF_8));
            serializer.writeInt1(0); // no database
            serializer.writeInt2(33);
            serializer.writeNulTerminateString("");
            List<byte[]> replies = runCommand(serializer.toByteBuffer());
            Assertions.assertEquals(1, replies.size());
            Assertions.assertEquals((byte) 0x00, replies.get(0)[0], "OK packet for a response of " + length + " bytes");
            Assertions.assertEquals("lenenc_" + length, context.getQualifiedUser());
        }
    }

    /**
     * The connection closes while a switch to carol is under way, once authentication has named carol on the
     * session: the slot it releases is alice's, and carol's other connection stays counted.
     */
    @Test
    public void testConnectionClosedDuringASwitchReleasesThePreviousUser() throws Exception {
        ConnectScheduler scheduler = switchToSecurityIntegrationUser();
        ConnectContext carolsOtherConnection = new ConnectContext();
        carolsOtherConnection.setGlobalStateMgr(GlobalStateMgr.getCurrentState());
        carolsOtherConnection.setQualifiedUser("carol");
        carolsOtherConnection.setConnectionId(2);
        Assertions.assertTrue(scheduler.registerConnection(carolsOtherConnection).first);

        whileSwitching = () -> scheduler.unregisterConnection(context);
        runChangeUser("carol", "carol_password", null);

        Assertions.assertEquals(Map.of("carol", 1), userConnections(scheduler));
    }

    /**
     * Registers this connection with a scheduler, as the MySQL server does, and switches it from root to alice, a
     * user of an LDAP security integration that lets the group analysts in.
     */
    private ConnectScheduler switchToSecurityIntegrationUser() throws Exception {
        Map<String, String> properties = new HashMap<>();
        properties.put(SecurityIntegration.SECURITY_INTEGRATION_PROPERTY_TYPE_KEY,
                AuthPlugin.Server.AUTHENTICATION_LDAP_SIMPLE.name());
        properties.put(SimpleLDAPSecurityIntegration.AUTHENTICATION_LDAP_SIMPLE_SERVER_HOST, "localhost");
        properties.put(SimpleLDAPSecurityIntegration.AUTHENTICATION_LDAP_SIMPLE_SERVER_PORT, "389");
        properties.put(SimpleLDAPSecurityIntegration.AUTHENTICATION_LDAP_SIMPLE_BIND_DN_PATTERN,
                "uid=${USER},ou=People,dc=example,dc=com");
        properties.put(SimpleLDAPSecurityIntegration.AUTHENTICATION_LDAP_SIMPLE_GROUP_SOURCE, "memberof");
        properties.put(SecurityIntegration.SECURITY_INTEGRATION_GROUP_ALLOWED_LOGIN, "analysts");
        authMgr.replayCreateSecurityIntegration(LDAP_SECURITY_INTEGRATION, properties);
        Config.authentication_chain = new String[] {"native", LDAP_SECURITY_INTEGRATION};

        new MockUp<LDAPAuthProvider>() {
            @Mock
            public UserIdentity authenticate(AccessControlContext authContext, UserIdentity userIdentity,
                                             AuthCredentials cred) throws AuthenticationException {
                String user = userIdentity.getUser();
                if (!DIRECTORY.containsKey(user)
                        || !new String(cred.rawSecret(), StandardCharsets.UTF_8).equals(user + "_password")) {
                    throw new AuthenticationException("invalid credentials");
                }
                // everything an authentication provider writes on the session
                authContext.setDistinguishedName("uid=" + user + ",ou=People,dc=example,dc=com");
                authContext.setAuthenticatorGroups(new HashSet<>(Set.of(DIRECTORY.get(user))));
                authContext.setAuthenticatedUserName(user);
                authContext.setAuthToken("token of " + user);
                return userIdentity;
            }
        };
        new MockUp<AuthorizationMgr>() {
            @Mock
            public Set<Long> getRoleIdListByGroup(String groupName) {
                Runnable hook = whileSwitching;
                whileSwitching = null;
                if (hook != null) {
                    hook.run();
                }
                Long roleId = GROUP_ROLES.get(groupName);
                return roleId == null ? Set.of() : Set.of(roleId);
            }
        };

        ConnectScheduler scheduler = new ConnectScheduler(1000);
        new MockUp<ExecuteEnv>() {
            @Mock
            public ConnectScheduler getScheduler() {
                return scheduler;
            }
        };
        context.setConnectionId(1);
        Assertions.assertTrue(scheduler.registerConnection(context).first);

        List<byte[]> replies = runChangeUser("alice", "alice_password", null);
        Assertions.assertEquals(1, replies.size());
        Assertions.assertEquals((byte) 0x00, replies.get(0)[0], "OK packet");
        Assertions.assertEquals("alice", context.getQualifiedUser());
        Assertions.assertEquals(Set.of(GROUP_ROLES.get("analysts")), context.getCurrentRoleIds());
        context.getSessionVariable().setResourceGroup("rg_alice");
        return scheduler;
    }

    // runs one command the way the connection's read loop does and returns the packets sent for it
    private List<byte[]> runCommand(ByteBuffer packet) throws IOException {
        sentPackets.clear();
        packetToRead = packet;
        new ConnectProcessor(context).processOnce();
        return new ArrayList<>(sentPackets);
    }

    // switches the way a client of the security integration does: with the password in clear text and its trailing NUL
    private List<byte[]> runChangeUser(String user, String password, String database) throws IOException {
        return runCommand(createChangeUserPacket(user, password + "\0", database,
                AuthPlugin.Client.MYSQL_CLEAR_PASSWORD.toString()));
    }

    private static void assertSingleError(List<byte[]> replies, ErrorCode expected) {
        Assertions.assertEquals(1, replies.size(), "packets sent for one command");
        byte[] reply = replies.get(0);
        Assertions.assertEquals((byte) 0xff, reply[0], "ERR packet");
        Assertions.assertEquals(expected.getCode(), (reply[1] & 0xff) | (reply[2] & 0xff) << 8);
    }

    private static Map<String, Integer> userConnections(ConnectScheduler scheduler) {
        Map<String, Integer> connections = new HashMap<>();
        scheduler.getUserConnectionMap().forEach((user, count) -> connections.put(user, count.get()));
        return connections;
    }

    private void assertStateError(ErrorCode expected) {
        Assertions.assertEquals(QueryState.MysqlStateType.ERR, context.getState().getStateType());
        Assertions.assertEquals(expected, context.getState().getErrorCode());
    }

    // everything a failed switch has to leave as it was
    private static Map<String, Object> loginState(ConnectContext context) {
        AccessControlContext auth = context.getAccessControlContext();
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("user identity", auth.getCurrentUserIdentity());
        state.put("qualified user", auth.getQualifiedUser());
        state.put("role ids", Set.copyOf(auth.getCurrentRoleIds()));
        state.put("groups", Set.copyOf(auth.getGroups()));
        state.put("authenticator groups", Set.copyOf(auth.getAuthenticatorGroups()));
        state.put("distinguished name", auth.getDistinguishedName());
        state.put("security integration", auth.getSecurityIntegration());
        state.put("authentication provider", auth.getAuthenticationProvider());
        state.put("authenticated user name", auth.getAuthenticatedUserName());
        state.put("auth token", auth.getAuthToken());
        state.put("auth plugin", auth.getAuthPlugin());
        state.put("auth data salt", auth.getAuthDataSalt());
        state.put("bypass authorizer check", auth.isBypassAuthorizerCheck());
        state.put("catalog", context.getCurrentCatalog());
        state.put("database", context.getDatabase());
        state.put("resource group", context.getSessionVariable().getResourceGroup());
        return state;
    }

    /**
     * Helper method to create a change user packet
     */
    private ByteBuffer createChangeUserPacket(String username, String password, String database) {
        // no plugin name, as for mysql_native_password
        return createChangeUserPacket(username, password, database, "");
    }

    private ByteBuffer createChangeUserPacket(String username, String password, String database, String clientPlugin) {
        MysqlSerializer serializer = MysqlSerializer.newInstance();
        
        // Command code for COM_CHANGE_USER
        serializer.writeInt1(MysqlCommand.COM_CHANGE_USER.getCommandCode());
        
        // Username
        serializer.writeNulTerminateString(username);
        
        // Auth response (password)
        byte[] authResponse;
        if (password.isEmpty()) {
            authResponse = MysqlPassword.EMPTY_PASSWORD;
        } else {
            // For testing, we'll use the password directly as auth response
            // In real scenario, this would be scrambled
            authResponse = password.getBytes(StandardCharsets.UTF_8);
        }
        serializer.writeInt1(authResponse.length);
        serializer.writeBytes(authResponse);
        
        // Database name (null-terminated)
        if (database != null) {
            serializer.writeNulTerminateString(database);
        } else {
            serializer.writeInt1(0); // Empty string
        }
        
        // Character set
        serializer.writeInt2(33); // UTF8
        
        // Plugin name, which tells how the auth response is framed
        serializer.writeNulTerminateString(clientPlugin);
        
        return serializer.toByteBuffer();
    }
}