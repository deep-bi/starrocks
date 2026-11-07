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

package com.starrocks.authentication;

import com.starrocks.authorization.AuthorizationMgr;
import com.starrocks.authorization.DefaultAuthorizationProvider;
import com.starrocks.authorization.NativeAccessController;
import com.starrocks.authorization.PrivilegeType;
import com.starrocks.catalog.UserIdentity;
import com.starrocks.common.Config;
import com.starrocks.common.DdlException;
import com.starrocks.mysql.MysqlProto;
import com.starrocks.mysql.privilege.AuthPlugin;
import com.starrocks.qe.ConnectContext;
import com.starrocks.qe.DDLStmtExecutor;
import com.starrocks.server.GlobalStateMgr;
import com.starrocks.sql.ast.CreateUserStmt;
import com.starrocks.sql.ast.UserAuthOption;
import com.starrocks.sql.ast.UserRef;
import com.starrocks.sql.parser.NodePosition;
import com.starrocks.utframe.UtFrameUtils;
import mockit.Mock;
import mockit.MockUp;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;


public class AuthenticationHandlerTest {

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

    @BeforeEach
    public void setUp() throws Exception {

        new MockUp<LDAPGroupProvider>() {
            @Mock
            public void init() throws DdlException {
                // do nothing
            }
        };
    }

    @Test
    public void testLdapDNMappingGroup() throws Exception {
        AuthenticationMgr authenticationMgr = new AuthenticationMgr();
        GlobalStateMgr.getCurrentState().setAuthenticationMgr(authenticationMgr);

        authenticationMgr.createUser(new CreateUserStmt(
                new UserRef("ldap_user", "%", false, NodePosition.ZERO),
                true,
                new UserAuthOption("AUTHENTICATION_LDAP_SIMPLE",
                        "uid=ldap_user,ou=company,dc=example,dc=com",
                        false, NodePosition.ZERO),
                List.of(), Map.of(), NodePosition.ZERO));

        new MockUp<LDAPAuthProvider>() {
            @Mock
            private void checkPassword(String dn, String password) throws Exception {
                // mock: always success
            }

            @Mock
            private String findUserDNByRoot(String user, AccessControlContext ctx) throws Exception {
                return "uid=test,ou=People,dc=starrocks,dc=com";
            }
        };

        Map<String, String> properties = new HashMap<>();
        properties.put(GroupProvider.GROUP_PROVIDER_PROPERTY_TYPE_KEY, "ldap");
        properties.put(LDAPGroupProvider.LDAP_USER_SEARCH_ATTR, "uid");

        String groupName = "ldap_group_provider";
        authenticationMgr.replayCreateGroupProvider(groupName, properties);
        Config.group_provider = new String[] {groupName};
        LDAPGroupProvider ldapGroupProvider = (LDAPGroupProvider) authenticationMgr.getGroupProvider(groupName);

        Map<String, Set<String>> groups = new HashMap<>();
        groups.put("ldap_user", Set.of("group1", "group2"));
        groups.put("uid=ldap_user,ou=company,dc=example,dc=com", Set.of("group3", "group4"));
        groups.put("u1", Set.of("group5"));
        groups.put("u2", Set.of("group6"));
        ldapGroupProvider.setUserToGroupCache(groups);

        ConnectContext context = new ConnectContext();
        AccessControlContext authCtx = context.getAccessControlContext();
        AuthenticationHandler.authenticate(context,
                MysqlProto.handshakeCredentials("ldap_user", "\0".getBytes(StandardCharsets.UTF_8),
                        AuthPlugin.Client.MYSQL_CLEAR_PASSWORD.toString(), "%"));

        Assertions.assertEquals("ldap_user", authCtx.getQualifiedUser());
        Assertions.assertEquals("uid=ldap_user,ou=company,dc=example,dc=com", authCtx.getDistinguishedName());

        Assertions.assertEquals(Set.of("group1", "group2"),
                ldapGroupProvider.getGroup(authCtx.getCurrentUserIdentity(), authCtx.getDistinguishedName()));

        properties = new HashMap<>();
        properties.put(GroupProvider.GROUP_PROVIDER_PROPERTY_TYPE_KEY, "ldap");

        groupName = "ldap_group_provider2";
        authenticationMgr.replayCreateGroupProvider(groupName, properties);
        Config.group_provider = new String[] {groupName};
        LDAPGroupProvider ldapGroupProvider2 = (LDAPGroupProvider) authenticationMgr.getGroupProvider(groupName);

        Map<String, Set<String>> groups2 = new HashMap<>();
        groups2.put("ldap_user", Set.of("group1", "group2"));
        groups2.put("uid=ldap_user,ou=company,dc=example,dc=com", Set.of("group3", "group4"));
        groups2.put("u1", Set.of("group5"));
        groups2.put("u2", Set.of("group6"));
        ldapGroupProvider2.setUserToGroupCache(groups2);
        Assertions.assertEquals(Set.of("group3", "group4"),
                ldapGroupProvider2.getGroup(authCtx.getCurrentUserIdentity(), authCtx.getDistinguishedName()));
    }

    @Test
    public void testGroupRoleNameMappingForStoredLdapUser() throws Exception {
        assertGroupRoleNameMappingAtLogin(false);
    }

    @Test
    public void testGroupRoleNameMappingForEphemeralLdapUser() throws Exception {
        assertGroupRoleNameMappingAtLogin(true);
    }

    private void assertGroupRoleNameMappingAtLogin(boolean ephemeral) throws Exception {
        GlobalStateMgr globalStateMgr = GlobalStateMgr.getCurrentState();
        AuthenticationMgr savedAuthenticationMgr = globalStateMgr.getAuthenticationMgr();
        AuthorizationMgr savedAuthorizationMgr = globalStateMgr.getAuthorizationMgr();
        boolean savedMapGroupsToRoles = Config.authorization_map_groups_to_roles_by_name;
        boolean savedEnableAuthCheck = Config.enable_auth_check;
        String[] savedGroupProviders = Config.group_provider;
        String[] savedAuthenticationChain = Config.authentication_chain;
        try {
            Config.authorization_map_groups_to_roles_by_name = true;
            Config.enable_auth_check = true;
            Config.group_provider = new String[] {"mapping_groups"};
            Config.authentication_chain = new String[] {"native", "mapping_ldap"};

            AuthenticationMgr authenticationMgr = new AuthenticationMgr();
            AuthorizationMgr authorizationMgr = new AuthorizationMgr(new DefaultAuthorizationProvider());
            globalStateMgr.setAuthenticationMgr(authenticationMgr);
            globalStateMgr.setAuthorizationMgr(authorizationMgr);

            ConnectContext adminContext = new ConnectContext();
            DDLStmtExecutor.execute(UtFrameUtils.parseStmtWithNewParser(
                    "create role analysts", adminContext), adminContext);
            DDLStmtExecutor.execute(UtFrameUtils.parseStmtWithNewParser(
                    "grant operate on system to role analysts", adminContext), adminContext);
            Long roleId = authorizationMgr.getRoleIdByNameAllowNull("analysts");

            authenticationMgr.replayCreateGroupProvider("mapping_groups", Map.of(
                    GroupProvider.GROUP_PROVIDER_PROPERTY_TYPE_KEY, "ldap",
                    LDAPGroupProvider.LDAP_USER_SEARCH_ATTR, "uid"));
            Set<String> groups = Set.of("analysts", "no_matching_role");
            LDAPGroupProvider groupProvider = (LDAPGroupProvider) authenticationMgr.getGroupProvider("mapping_groups");
            groupProvider.setUserToGroupCache(Map.of("ldap_user", groups));

            String userDn = "uid=ldap_user,ou=company,dc=example,dc=com";
            if (ephemeral) {
                authenticationMgr.replayCreateSecurityIntegration("mapping_ldap", Map.of(
                        SecurityIntegration.SECURITY_INTEGRATION_PROPERTY_TYPE_KEY, "authentication_ldap_simple",
                        SimpleLDAPSecurityIntegration.AUTHENTICATION_LDAP_SIMPLE_SERVER_HOST, "localhost",
                        SimpleLDAPSecurityIntegration.AUTHENTICATION_LDAP_SIMPLE_BIND_DN_PATTERN,
                        "uid=${USER},ou=company,dc=example,dc=com",
                        SecurityIntegration.SECURITY_INTEGRATION_PROPERTY_GROUP_PROVIDER, "mapping_groups"));
            } else {
                CreateUserStmt createUserStmt = new CreateUserStmt(new UserRef("ldap_user", "%", false, NodePosition.ZERO),
                        true, new UserAuthOption("AUTHENTICATION_LDAP_SIMPLE", userDn, false, NodePosition.ZERO),
                        List.of(), Map.of(), NodePosition.ZERO);
                authenticationMgr.createUser(createUserStmt);
            }

            new MockUp<LDAPAuthProvider>() {
                @Mock
                public void checkPassword(String dn, String password) {
                    Assertions.assertEquals(userDn, dn);
                    Assertions.assertEquals("ldap_password", password);
                }
            };

            ConnectContext context = new ConnectContext();
            UserIdentity user = AuthenticationHandler.authenticate(context, AuthCredentials.ofPassword(
                    "ldap_user", "ldap_password", AuthChannel.HTTP, "127.0.0.1"));

            Assertions.assertEquals(ephemeral, user.isEphemeral());
            Assertions.assertEquals(groups, context.getGroups());
            Assertions.assertEquals(Set.of(roleId), context.getCurrentRoleIds());
            Assertions.assertTrue(authorizationMgr.getRoleIdListByGroup("analysts").isEmpty());
            new NativeAccessController().checkSystemAction(context, PrivilegeType.OPERATE);
        } finally {
            Config.authorization_map_groups_to_roles_by_name = savedMapGroupsToRoles;
            Config.enable_auth_check = savedEnableAuthCheck;
            Config.group_provider = savedGroupProviders;
            Config.authentication_chain = savedAuthenticationChain;
            globalStateMgr.setAuthenticationMgr(savedAuthenticationMgr);
            globalStateMgr.setAuthorizationMgr(savedAuthorizationMgr);
        }
    }
}
