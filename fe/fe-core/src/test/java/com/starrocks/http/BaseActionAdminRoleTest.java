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

package com.starrocks.http;

import com.starrocks.authentication.AuthenticationMgr;
import com.starrocks.authorization.AccessDeniedException;
import com.starrocks.authorization.AuthorizationMgr;
import com.starrocks.authorization.DefaultAuthorizationProvider;
import com.starrocks.authorization.MockedLocalMetaStore;
import com.starrocks.authorization.PrivilegeBuiltinConstants;
import com.starrocks.authorization.RBACMockedMetadataMgr;
import com.starrocks.catalog.UserIdentity;
import com.starrocks.common.Config;
import com.starrocks.http.rest.RestBaseAction;
import com.starrocks.qe.ConnectContext;
import com.starrocks.qe.DDLStmtExecutor;
import com.starrocks.qe.GlobalVariable;
import com.starrocks.server.GlobalStateMgr;
import com.starrocks.sql.ast.CreateUserStmt;
import com.starrocks.utframe.UtFrameUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

// Regression coverage for BaseAction#checkAdminRole not expanding nested role grants,
// e.g. a role granted db_admin/user_admin and then granted to a user (rather than db_admin/user_admin
// being granted to the user directly).
public class BaseActionAdminRoleTest {

    private ConnectContext ctx;

    static class TestableRestBaseAction extends RestBaseAction {
        TestableRestBaseAction() {
            super(null);
        }

        void assertOwnsAdminRole(ConnectContext connectContext) throws AccessDeniedException {
            checkAdminRole(connectContext);
        }
    }

    private void setCurrentUserAndRoles(ConnectContext ctx, UserIdentity userIdentity) {
        ctx.setCurrentUserIdentity(userIdentity);
        ctx.setCurrentRoleIds(userIdentity);
    }

    @BeforeEach
    public void setUp() throws Exception {
        ctx = UtFrameUtils.initCtxForNewPrivilege(UserIdentity.ROOT);
        UtFrameUtils.setUpForPersistTest();

        GlobalStateMgr globalStateMgr = GlobalStateMgr.getCurrentState();
        MockedLocalMetaStore localMetastore = new MockedLocalMetaStore(globalStateMgr, globalStateMgr.getRecycleBin(), null);
        localMetastore.init();
        globalStateMgr.setLocalMetastore(localMetastore);
        globalStateMgr.setMetadataMgr(new RBACMockedMetadataMgr(localMetastore, globalStateMgr.getConnectorMgr()));

        globalStateMgr.setAuthenticationMgr(new AuthenticationMgr());
        globalStateMgr.setAuthorizationMgr(new AuthorizationMgr(new DefaultAuthorizationProvider()));

        GlobalVariable.setActivateAllRolesOnLogin(true);
    }

    @AfterEach
    public void tearDown() throws Exception {
        Config.authorization_map_groups_to_roles_by_name = false;
        UtFrameUtils.tearDownForPersisTest();
    }

    private UserIdentity createUser(String name) throws Exception {
        CreateUserStmt createUserStmt = (CreateUserStmt) UtFrameUtils.parseStmtWithNewParser(
                "create user " + name, ctx);
        ctx.getGlobalStateMgr().getAuthenticationMgr().createUser(createUserStmt);
        return new UserIdentity(createUserStmt.getUser().getUser(), createUserStmt.getUser().getHost(),
                createUserStmt.getUser().isDomain());
    }

    @Test
    public void testNestedRoleGrantingDbAdminAndUserAdminIsHonored() throws Exception {
        TestableRestBaseAction action = new TestableRestBaseAction();
        UserIdentity nestedAdminUser = createUser("nested_admin_user");

        DDLStmtExecutor.execute(UtFrameUtils.parseStmtWithNewParser(
                "create role my_admins;", ctx), ctx);
        // db_admin/user_admin are granted to the intermediate role, not to the user directly
        DDLStmtExecutor.execute(UtFrameUtils.parseStmtWithNewParser(
                "grant db_admin to role my_admins;", ctx), ctx);
        DDLStmtExecutor.execute(UtFrameUtils.parseStmtWithNewParser(
                "grant user_admin to role my_admins;", ctx), ctx);
        DDLStmtExecutor.execute(UtFrameUtils.parseStmtWithNewParser(
                "grant my_admins to nested_admin_user;", ctx), ctx);

        setCurrentUserAndRoles(ctx, nestedAdminUser);
        // the session only carries the directly-granted my_admins role id; checkAdminRole
        // must expand it to find the inherited db_admin/user_admin roles
        Assertions.assertDoesNotThrow(() -> action.assertOwnsAdminRole(ctx));

        setCurrentUserAndRoles(ctx, UserIdentity.ROOT);
    }

    @Test
    public void testRoleMissingOneOfDbAdminOrUserAdminIsDenied() throws Exception {
        TestableRestBaseAction action = new TestableRestBaseAction();
        UserIdentity partialAdminUser = createUser("partial_admin_user");

        DDLStmtExecutor.execute(UtFrameUtils.parseStmtWithNewParser(
                "create role db_admin_only;", ctx), ctx);
        // only db_admin is nested in, user_admin is missing
        DDLStmtExecutor.execute(UtFrameUtils.parseStmtWithNewParser(
                "grant db_admin to role db_admin_only;", ctx), ctx);
        DDLStmtExecutor.execute(UtFrameUtils.parseStmtWithNewParser(
                "grant db_admin_only to partial_admin_user;", ctx), ctx);

        setCurrentUserAndRoles(ctx, partialAdminUser);
        Assertions.assertThrows(AccessDeniedException.class, () -> action.assertOwnsAdminRole(ctx));

        setCurrentUserAndRoles(ctx, UserIdentity.ROOT);
    }

    @Test
    public void testUnrelatedRoleIsDenied() throws Exception {
        TestableRestBaseAction action = new TestableRestBaseAction();
        UserIdentity plainUser = createUser("plain_user");

        DDLStmtExecutor.execute(UtFrameUtils.parseStmtWithNewParser(
                "create role plain_role;", ctx), ctx);
        DDLStmtExecutor.execute(UtFrameUtils.parseStmtWithNewParser(
                "grant plain_role to plain_user;", ctx), ctx);

        setCurrentUserAndRoles(ctx, plainUser);
        Assertions.assertThrows(AccessDeniedException.class, () -> action.assertOwnsAdminRole(ctx));

        setCurrentUserAndRoles(ctx, UserIdentity.ROOT);
    }

    @Test
    public void testGrantedButInactiveAdminRolesCount() throws Exception {
        // a login with activate_all_roles_on_login off activates only default roles, and an HTTP request cannot run
        // SET ROLE: the roles granted to the user count whether active or not
        GlobalVariable.setActivateAllRolesOnLogin(false);
        TestableRestBaseAction action = new TestableRestBaseAction();
        UserIdentity directAdminUser = createUser("direct_inactive_admin_user");
        UserIdentity nestedAdminUser = createUser("nested_inactive_admin_user");
        UserIdentity partialAdminUser = createUser("partial_inactive_admin_user");

        DDLStmtExecutor.execute(UtFrameUtils.parseStmtWithNewParser(
                "grant db_admin, user_admin to direct_inactive_admin_user;", ctx), ctx);
        DDLStmtExecutor.execute(UtFrameUtils.parseStmtWithNewParser(
                "create role inactive_admins;", ctx), ctx);
        DDLStmtExecutor.execute(UtFrameUtils.parseStmtWithNewParser(
                "grant db_admin, user_admin to role inactive_admins;", ctx), ctx);
        DDLStmtExecutor.execute(UtFrameUtils.parseStmtWithNewParser(
                "grant inactive_admins to nested_inactive_admin_user;", ctx), ctx);
        DDLStmtExecutor.execute(UtFrameUtils.parseStmtWithNewParser(
                "grant db_admin to partial_inactive_admin_user;", ctx), ctx);

        Set<Long> grantedRoleIds = Set.of(PrivilegeBuiltinConstants.DB_ADMIN_ROLE_ID,
                PrivilegeBuiltinConstants.USER_ADMIN_ROLE_ID,
                GlobalStateMgr.getCurrentState().getAuthorizationMgr().getRoleIdByNameAllowNull("inactive_admins"));
        for (UserIdentity user : List.of(directAdminUser, nestedAdminUser)) {
            setCurrentUserAndRoles(ctx, user);
            Set<Long> sessionRoleIds = new HashSet<>(ctx.getCurrentRoleIds());
            // no granted role is a default role, so the session alone carries no admin role
            Assertions.assertTrue(Collections.disjoint(sessionRoleIds, grantedRoleIds));
            Assertions.assertDoesNotThrow(() -> action.assertOwnsAdminRole(ctx));
            // the check reads the granted roles without activating them
            Assertions.assertEquals(sessionRoleIds, ctx.getCurrentRoleIds());
        }

        // granted, but without user_admin
        setCurrentUserAndRoles(ctx, partialAdminUser);
        Assertions.assertThrows(AccessDeniedException.class, () -> action.assertOwnsAdminRole(ctx));

        setCurrentUserAndRoles(ctx, UserIdentity.ROOT);
    }

    @Test
    public void testGroupRolesCount() throws Exception {
        // roles granted to the user's groups are not granted to the user: the check reads them from the groups
        GlobalVariable.setActivateAllRolesOnLogin(false);
        TestableRestBaseAction action = new TestableRestBaseAction();
        UserIdentity groupAdminUser = createUser("group_admin_user");
        DDLStmtExecutor.execute(UtFrameUtils.parseStmtWithNewParser(
                "grant db_admin, user_admin to external group admin_group;", ctx), ctx);

        ctx.setCurrentUserIdentity(groupAdminUser);
        ctx.setGroups(Set.of("admin_group"));
        ctx.setCurrentRoleIds(groupAdminUser, ctx.getGroups());
        Assertions.assertDoesNotThrow(() -> action.assertOwnsAdminRole(ctx));

        ctx.setGroups(Set.of("other_group"));
        ctx.setCurrentRoleIds(groupAdminUser, ctx.getGroups());
        Assertions.assertThrows(AccessDeniedException.class, () -> action.assertOwnsAdminRole(ctx));

        setCurrentUserAndRoles(ctx, UserIdentity.ROOT);
    }

    @Test
    public void testRoleHeldByGroupNameCounts() throws Exception {
        // authorization_map_groups_to_roles_by_name: the group ops_admins holds the role ops_admins
        TestableRestBaseAction action = new TestableRestBaseAction();
        UserIdentity opsUser = createUser("ops_user");
        DDLStmtExecutor.execute(UtFrameUtils.parseStmtWithNewParser("create role ops_admins;", ctx), ctx);
        DDLStmtExecutor.execute(UtFrameUtils.parseStmtWithNewParser(
                "grant db_admin, user_admin to role ops_admins;", ctx), ctx);

        ctx.setCurrentUserIdentity(opsUser);
        ctx.setGroups(Set.of("ops_admins"));
        ctx.setCurrentRoleIds(opsUser, ctx.getGroups());
        Assertions.assertThrows(AccessDeniedException.class, () -> action.assertOwnsAdminRole(ctx));

        Config.authorization_map_groups_to_roles_by_name = true;
        ctx.setCurrentRoleIds(opsUser, ctx.getGroups());
        Assertions.assertDoesNotThrow(() -> action.assertOwnsAdminRole(ctx));

        // built-in roles are never matched by name
        ctx.setGroups(Set.of("root", "db_admin", "user_admin"));
        ctx.setCurrentRoleIds(opsUser, ctx.getGroups());
        Assertions.assertThrows(AccessDeniedException.class, () -> action.assertOwnsAdminRole(ctx));

        setCurrentUserAndRoles(ctx, UserIdentity.ROOT);
    }

    @Test
    public void testSecurityIntegrationUserCountsSessionRoles() {
        // a security integration user has no stored account: only the roles its login activated count
        TestableRestBaseAction action = new TestableRestBaseAction();
        ctx.setCurrentUserIdentity(UserIdentity.createEphemeralUserIdent("si_admin_user", "%"));

        ctx.setCurrentRoleIds(new HashSet<>(Set.of(PrivilegeBuiltinConstants.DB_ADMIN_ROLE_ID,
                PrivilegeBuiltinConstants.USER_ADMIN_ROLE_ID)));
        Assertions.assertDoesNotThrow(() -> action.assertOwnsAdminRole(ctx));

        ctx.setCurrentRoleIds(new HashSet<>());
        Assertions.assertThrows(AccessDeniedException.class, () -> action.assertOwnsAdminRole(ctx));

        setCurrentUserAndRoles(ctx, UserIdentity.ROOT);
    }

    @Test
    public void testMissingUserIsDenied() {
        TestableRestBaseAction action = new TestableRestBaseAction();
        ctx.setCurrentUserIdentity(null);
        Assertions.assertThrows(AccessDeniedException.class, () -> action.assertOwnsAdminRole(ctx));

        setCurrentUserAndRoles(ctx, UserIdentity.ROOT);
    }
}
