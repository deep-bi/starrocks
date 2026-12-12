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

import com.starrocks.catalog.UserIdentity;
import com.starrocks.sql.analyzer.SemanticException;
import com.unboundid.ldap.listener.InMemoryDirectoryServer;
import com.unboundid.ldap.listener.InMemoryDirectoryServerConfig;
import com.unboundid.ldap.listener.InMemoryListenerConfig;
import com.unboundid.ldap.listener.interceptor.InMemoryInterceptedSearchRequest;
import com.unboundid.ldap.listener.interceptor.InMemoryOperationInterceptor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import javax.naming.NamingEnumeration;
import javax.naming.NamingException;
import javax.naming.PartialResultException;
import javax.naming.SizeLimitExceededException;
import javax.naming.directory.BasicAttribute;
import javax.naming.directory.BasicAttributes;
import javax.naming.directory.SearchControls;
import javax.naming.directory.SearchResult;
import javax.naming.ldap.Control;
import javax.naming.ldap.LdapContext;
import javax.naming.ldap.PagedResultsControl;
import javax.naming.ldap.PagedResultsResponseControl;

/**
 * Group search paging with {@code ldap_search_page_size}.
 * <p>
 * The in-memory directory caps the entries of each search, so of each page, as Active Directory's MaxPageSize
 * does, which shows the case the property is for. Referrals and an entry cap on one page of several cannot be
 * produced by that directory, so those cases use a mocked {@link LdapContext}.
 */
class LDAPGroupProviderPagingTest {
    private static final String BASE_DN = "dc=starrocks,dc=com";
    private static final String PEOPLE_DN = "ou=People," + BASE_DN;
    private static final String GROUPS_DN = "ou=Groups," + BASE_DN;
    private static final String ADMIN_DN = "cn=admin," + BASE_DN;
    private static final String ADMIN_PWD = "admin-secret";
    private static final String ALICE_DN = "uid=alice," + PEOPLE_DN;
    private static final String BOB_DN = "uid=bob," + PEOPLE_DN;
    /** Port 1 is privileged and closed; used where the directory is mocked or never contacted. */
    private static final String UNREACHABLE_URL = "ldap://127.0.0.1:1";

    private final AtomicInteger searches = new AtomicInteger();
    private final AtomicInteger pagedSearches = new AtomicInteger();
    private InMemoryDirectoryServer directory;
    private LDAPGroupProvider provider;

    @AfterEach
    public void tearDown() {
        if (provider != null) {
            provider.destroy();
            provider = null;
        }
        if (directory != null) {
            directory.shutDown(true);
            directory = null;
        }
    }

    /**
     * Test case: a group filter that matches three groups, on a directory that returns at most two entries for
     *            one search, without ldap_search_page_size
     * Test point: the search is truncated, so the refresh fails and a new provider resolves no group; no
     *             search asks for paging.
     */
    @Test
    public void testServerEntryCapFailsTheUnpagedRefresh() throws Exception {
        startDirectory(2);
        provider = new LDAPGroupProvider("paging_test_provider", properties(directoryUrl(), null));

        provider.refreshGroups();

        Assertions.assertEquals(Set.of(), groupsOf(provider, "alice", null));
        Assertions.assertEquals(1, searches.get());
        Assertions.assertEquals(0, pagedSearches.get());
    }

    /**
     * Test case: the same directory and filter with ldap_search_page_size = 2
     * Test point: the provider reads the three groups in two pages, each within the cap, following the cookie
     *             the directory returns, and stops after the last page.
     */
    @Test
    public void testPagingReadsEveryGroupPastTheServerEntryCap() throws Exception {
        startDirectory(2);
        provider = new LDAPGroupProvider("paging_test_provider", properties(directoryUrl(), "2"));

        provider.refreshGroups();

        Assertions.assertEquals(Set.of("SR Analysts", "Data Platform", "Data Science"),
                groupsOf(provider, "alice", null));
        Assertions.assertEquals(Set.of("Data Platform"), groupsOf(provider, "bob", null));
        Assertions.assertEquals(2, searches.get());
        Assertions.assertEquals(2, pagedSearches.get());
    }

    /**
     * Test case: a page that ends with unfollowed referrals and a cookie for the next page
     * Test point: the referrals end only that page: the provider asks for the next page with the cookie the
     *             server sent and loads the groups of both pages.
     */
    @Test
    public void testReferralsEndOnlyTheirPage() throws Exception {
        // Each page is a mock of its own, stubbed before ctx.search: stubbing it inside thenReturn(...) would
        // throw UnfinishedStubbingException.
        NamingEnumeration<SearchResult> firstPage = page(group("SR Analysts", ALICE_DN),
                new PartialResultException("Unprocessed Continuation Reference(s)"));
        NamingEnumeration<SearchResult> lastPage = page(group("Data Platform", ALICE_DN, BOB_DN), null);
        LdapContext ctx = Mockito.mock(LdapContext.class);
        Mockito.when(ctx.search(Mockito.anyString(), Mockito.anyString(), Mockito.any(SearchControls.class)))
                .thenReturn(firstPage)
                .thenReturn(lastPage);
        Mockito.when(ctx.getResponseControls())
                .thenReturn(pageResponse("page-2"))
                .thenReturn(pageResponse(""));
        LDAPGroupProvider provider = withContext(new LDAPGroupProvider("paging_test_provider",
                properties(UNREACHABLE_URL, "1")), ctx);

        provider.refreshGroups();

        Assertions.assertEquals(Set.of("SR Analysts", "Data Platform"), groupsOf(provider, "alice", ALICE_DN));
        Assertions.assertEquals(Set.of("Data Platform"), groupsOf(provider, "bob", BOB_DN));
        ArgumentCaptor<Control[]> sent = ArgumentCaptor.forClass(Control[].class);
        Mockito.verify(ctx, Mockito.times(2)).setRequestControls(sent.capture());
        assertPageRequest(sent.getAllValues().get(0), null);
        assertPageRequest(sent.getAllValues().get(1), "page-2");
    }

    /**
     * Test case: the entry cap is hit on the second page, with a complete cache from an earlier refresh
     * Test point: as without paging, a truncated answer fails the refresh: the earlier cache keeps serving,
     *             the groups of the first page are not published, and no further page is requested.
     */
    @Test
    public void testSizeLimitOnALaterPageKeepsThePreviousCache() throws Exception {
        NamingEnumeration<SearchResult> firstPage = page(group("Data Platform", ALICE_DN, BOB_DN), null);
        NamingEnumeration<SearchResult> cappedPage = page(group("SR Analysts", ALICE_DN),
                new SizeLimitExceededException());
        LdapContext ctx = Mockito.mock(LdapContext.class);
        Mockito.when(ctx.search(Mockito.anyString(), Mockito.anyString(), Mockito.any(SearchControls.class)))
                .thenReturn(firstPage)
                .thenReturn(cappedPage);
        Mockito.when(ctx.getResponseControls()).thenReturn(pageResponse("page-2"));
        LDAPGroupProvider provider = withContext(new LDAPGroupProvider("paging_test_provider",
                properties(UNREACHABLE_URL, "1")), ctx);
        provider.setUserToGroupCache(new HashMap<>(Map.of("alice", Set.of("Previous Group"))));
        provider.setLastSuccessfulRefreshTimeMs(System.currentTimeMillis());

        provider.refreshGroups();

        Assertions.assertEquals(Set.of("Previous Group"), groupsOf(provider, "alice", ALICE_DN));
        Assertions.assertEquals(Set.of(), groupsOf(provider, "bob", BOB_DN));
        Mockito.verify(ctx, Mockito.times(2))
                .search(Mockito.anyString(), Mockito.anyString(), Mockito.any(SearchControls.class));
    }

    /**
     * Test case: no ldap_search_page_size
     * Test point: no paging control is set and no response control is read, so the provider talks to the
     *             directory as it did before the property existed.
     */
    @Test
    public void testWithoutPageSizeNoPagingControlIsUsed() throws Exception {
        NamingEnumeration<SearchResult> onlyPage = page(group("Data Platform", ALICE_DN, BOB_DN), null);
        LdapContext ctx = Mockito.mock(LdapContext.class);
        Mockito.when(ctx.search(Mockito.anyString(), Mockito.anyString(), Mockito.any(SearchControls.class)))
                .thenReturn(onlyPage);
        LDAPGroupProvider provider = withContext(new LDAPGroupProvider("paging_test_provider",
                properties(UNREACHABLE_URL, null)), ctx);

        provider.refreshGroups();

        Assertions.assertEquals(Set.of("Data Platform"), groupsOf(provider, "bob", BOB_DN));
        Mockito.verify(ctx, Mockito.times(1))
                .search(Mockito.anyString(), Mockito.anyString(), Mockito.any(SearchControls.class));
        Mockito.verify(ctx, Mockito.never()).setRequestControls(Mockito.any());
        Mockito.verify(ctx, Mockito.never()).getResponseControls();
    }

    /**
     * Test case: CREATE or ALTER with a page size that is not a positive integer
     * Test point: checkProperty() refuses it with an error naming the property. Stored, a value that is not
     *             a number would fail every refresh, and 0 or less would go to the server as is.
     */
    @Test
    public void testPageSizeMustBeAPositiveInteger() {
        for (String invalid : List.of("0", "-1", "abc", "")) {
            LDAPGroupProvider invalidProvider =
                    new LDAPGroupProvider("paging_test_provider", properties(UNREACHABLE_URL, invalid));
            SemanticException e = Assertions.assertThrows(SemanticException.class, invalidProvider::checkProperty,
                    "page size '" + invalid + "' must be refused");
            Assertions.assertTrue(e.getMessage().contains(LDAPGroupProvider.LDAP_SEARCH_PAGE_SIZE), e.getMessage());
        }
        for (String valid : new String[] {"1", null}) {
            LDAPGroupProvider validProvider =
                    new LDAPGroupProvider("paging_test_provider", properties(UNREACHABLE_URL, valid));
            Assertions.assertDoesNotThrow(validProvider::checkProperty, "page size " + valid);
        }
    }

    /**
     * Test case: ALTER GROUP PROVIDER ... SET ("ldap_search_page_size" = ...) on a provider created without it
     * Test point: ALTER accepts the key, spelled in any case, because the LDAP provider type defines it.
     */
    @Test
    public void testAlterAcceptsThePageSize() {
        LDAPGroupProvider unpaged = new LDAPGroupProvider("paging_test_provider", properties(UNREACHABLE_URL, null));

        Assertions.assertEquals(Map.of(LDAPGroupProvider.LDAP_SEARCH_PAGE_SIZE, "500"),
                unpaged.canonicalizeAlterProperties(Map.of("LDAP_SEARCH_PAGE_SIZE", "500")));
    }

    /** Starts a directory with three groups that returns at most {@code entryCap} entries for one search. */
    private void startDirectory(int entryCap) throws Exception {
        InMemoryDirectoryServerConfig config = new InMemoryDirectoryServerConfig(BASE_DN);
        config.addAdditionalBindCredentials(ADMIN_DN, ADMIN_PWD);
        config.setListenerConfigs(InMemoryListenerConfig.createLDAPConfig("test", 0));
        config.setMaxSizeLimit(entryCap);
        config.addInMemoryOperationInterceptor(new InMemoryOperationInterceptor() {
            @Override
            public void processSearchRequest(InMemoryInterceptedSearchRequest request) {
                searches.incrementAndGet();
                if (request.getRequest().hasControl(PagedResultsControl.OID)) {
                    pagedSearches.incrementAndGet();
                }
            }
        });

        directory = new InMemoryDirectoryServer(config);
        directory.startListening();

        directory.add("dn: " + BASE_DN, "objectClass: top", "objectClass: domain", "dc: starrocks");
        directory.add("dn: " + PEOPLE_DN, "objectClass: top", "objectClass: organizationalUnit", "ou: People");
        directory.add("dn: " + GROUPS_DN, "objectClass: top", "objectClass: organizationalUnit", "ou: Groups");
        directory.add("dn: " + ALICE_DN, "objectClass: top", "objectClass: person",
                "objectClass: organizationalPerson", "objectClass: inetOrgPerson",
                "uid: alice", "cn: alice", "sn: Anderson");
        directory.add("dn: " + BOB_DN, "objectClass: top", "objectClass: person",
                "objectClass: organizationalPerson", "objectClass: inetOrgPerson",
                "uid: bob", "cn: bob", "sn: Brown");
        // alice is in all three groups, bob only in the second one.
        directory.add("dn: cn=SR Analysts," + GROUPS_DN, "objectClass: top", "objectClass: groupOfNames",
                "cn: SR Analysts", "member: " + ALICE_DN);
        directory.add("dn: cn=Data Platform," + GROUPS_DN, "objectClass: top", "objectClass: groupOfNames",
                "cn: Data Platform", "member: " + ALICE_DN, "member: " + BOB_DN);
        directory.add("dn: cn=Data Science," + GROUPS_DN, "objectClass: top", "objectClass: groupOfNames",
                "cn: Data Science", "member: " + ALICE_DN);
    }

    private String directoryUrl() {
        return "ldap://127.0.0.1:" + directory.getListenPort();
    }

    private static Map<String, String> properties(String url, String pageSize) {
        Map<String, String> properties = new HashMap<>();
        properties.put("type", "ldap");
        properties.put(LDAPGroupProvider.LDAP_LDAP_CONN_URL, url);
        properties.put(LDAPGroupProvider.LDAP_PROP_ROOT_DN_KEY, ADMIN_DN);
        properties.put(LDAPGroupProvider.LDAP_PROP_ROOT_PWD_KEY, ADMIN_PWD);
        properties.put(LDAPGroupProvider.LDAP_PROP_BASE_DN_KEY, BASE_DN);
        properties.put(LDAPGroupProvider.LDAP_SSL_CONN_ALLOW_INSECURE, "true");
        properties.put(LDAPGroupProvider.LDAP_USER_SEARCH_ATTR, "uid");
        properties.put(LDAPGroupProvider.LDAP_GROUP_FILTER, "(objectClass=groupOfNames)");
        if (pageSize != null) {
            properties.put(LDAPGroupProvider.LDAP_SEARCH_PAGE_SIZE, pageSize);
        }
        return properties;
    }

    private static LDAPGroupProvider withContext(LDAPGroupProvider provider, LdapContext ctx) throws Exception {
        LDAPGroupProvider spy = Mockito.spy(provider);
        Mockito.doReturn(ctx).when(spy).createDirContextOnConnection(Mockito.anyString(), Mockito.anyString());
        return spy;
    }

    private static SearchResult group(String name, String... memberDns) {
        BasicAttributes attributes = new BasicAttributes(true);
        attributes.put(new BasicAttribute("cn", name));
        BasicAttribute member = new BasicAttribute("member");
        for (String dn : memberDns) {
            member.add(dn);
        }
        attributes.put(member);
        return new SearchResult("cn=" + name, null, attributes);
    }

    /** One page holding {@code group}, ended normally when {@code endOfPage} is null, else by that exception. */
    @SuppressWarnings("unchecked")
    private static NamingEnumeration<SearchResult> page(SearchResult group, NamingException endOfPage)
            throws NamingException {
        NamingEnumeration<SearchResult> results = Mockito.mock(NamingEnumeration.class);
        if (endOfPage == null) {
            Mockito.when(results.hasMore()).thenReturn(true, false);
        } else {
            Mockito.when(results.hasMore()).thenReturn(true).thenThrow(endOfPage);
        }
        Mockito.when(results.next()).thenReturn(group);
        return results;
    }

    /**
     * The response controls of a page, with the cookie for the next one ("" after the last page). The
     * response value has the request's layout, SEQUENCE { size, cookie }, so a request control encodes it.
     */
    private static Control[] pageResponse(String cookie) throws IOException {
        byte[] value = new PagedResultsControl(0, cookie.getBytes(StandardCharsets.UTF_8), Control.NONCRITICAL)
                .getEncodedValue();
        return new Control[] {new PagedResultsResponseControl(PagedResultsResponseControl.OID, false, value)};
    }

    /** Checks that {@code controls} asks for a non-critical page of one entry, with {@code cookie}. */
    private static void assertPageRequest(Control[] controls, String cookie) throws IOException {
        byte[] cookieBytes = cookie == null ? null : cookie.getBytes(StandardCharsets.UTF_8);
        Assertions.assertEquals(1, controls.length);
        Assertions.assertEquals(PagedResultsControl.OID, controls[0].getID());
        Assertions.assertFalse(controls[0].isCritical());
        Assertions.assertArrayEquals(new PagedResultsControl(1, cookieBytes, Control.NONCRITICAL).getEncodedValue(),
                controls[0].getEncodedValue(), "page request with cookie " + cookie);
    }

    private static Set<String> groupsOf(LDAPGroupProvider provider, String user, String dn) {
        return provider.getGroup(UserIdentity.createEphemeralUserIdent(user, "%"), dn);
    }
}
