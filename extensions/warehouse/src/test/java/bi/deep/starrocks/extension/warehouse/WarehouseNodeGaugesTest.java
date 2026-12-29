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

package bi.deep.starrocks.extension.warehouse;

import com.starrocks.sql.ast.warehouse.CreateWarehouseStmt;
import com.starrocks.sql.ast.warehouse.DropWarehouseStmt;
import com.starrocks.system.ComputeNode;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Set;

public class WarehouseNodeGaugesTest {
    private static final String DEFAULT = "default_warehouse";
    private static final String RESEARCH = "research";

    private FakeFeEnvironment fe;
    private MultiWarehouseManager manager;
    private WarehouseNodeGauges gauges;

    @BeforeEach
    public void before() {
        WarehouseExtensionSettings.install(WarehouseExtensionSettings.of(true, false));
        fe = new FakeFeEnvironment();
        manager = new MultiWarehouseManager(fe);
        manager.initDefaultWarehouse();
        fe.servingManager = manager;
        gauges = new WarehouseNodeGauges(fe);
    }

    @AfterEach
    public void after() {
        WarehouseExtensionSettings.install(WarehouseExtensionSettings.defaults());
    }

    private void create(String name) throws Exception {
        manager.createWarehouse(new CreateWarehouseStmt(false, name, null, null));
    }

    private static String nodes(String warehouse) {
        return FakeFeEnvironment.warehouseSeries("warehouse_nodes", warehouse);
    }

    private static String aliveNodes(String warehouse) {
        return FakeFeEnvironment.warehouseSeries("warehouse_alive_nodes", warehouse);
    }

    /** Reads both gauges of a warehouse, as a scrape of the metrics endpoint does. */
    private void assertGauges(String warehouse, long expectedNodes, long expectedAlive) {
        Assertions.assertEquals(expectedNodes, fe.gauges.get(nodes(warehouse)).getAsLong(), nodes(warehouse));
        Assertions.assertEquals(expectedAlive, fe.gauges.get(aliveNodes(warehouse)).getAsLong(), aliveNodes(warehouse));
    }

    @Test
    public void everyWarehouseHasBothGauges() throws Exception {
        create(RESEARCH);
        create("etl");
        fe.addNode(1L, "cn-default", manager.getWarehouse(DEFAULT), true);
        fe.addNode(2L, "cn-research-0", manager.getWarehouse(RESEARCH), true);
        fe.addNode(3L, "cn-research-1", manager.getWarehouse(RESEARCH), false);

        gauges.registerNew();

        Assertions.assertEquals(Set.of(nodes(DEFAULT), aliveNodes(DEFAULT), nodes(RESEARCH), aliveNodes(RESEARCH),
                nodes("etl"), aliveNodes("etl")), fe.gauges.keySet());
        assertGauges(DEFAULT, 1, 1);
        assertGauges(RESEARCH, 2, 1);
        assertGauges("etl", 0, 0);
    }

    @Test
    public void aDeadNodeLowersOnlyTheAliveGaugeOfItsWarehouse() throws Exception {
        create(RESEARCH);
        fe.addNode(1L, "cn-default", manager.getWarehouse(DEFAULT), true);
        ComputeNode node = fe.addNode(2L, "cn-research", manager.getWarehouse(RESEARCH), true);
        gauges.registerNew();
        assertGauges(RESEARCH, 1, 1);

        node.setAlive(false);

        assertGauges(RESEARCH, 1, 0);
        assertGauges(DEFAULT, 1, 1);
    }

    @Test
    public void aNewWarehouseIsPublishedInTheNextRoundAndTheOthersOnlyOnce() throws Exception {
        gauges.registerNew();
        Assertions.assertEquals(Set.of(nodes(DEFAULT), aliveNodes(DEFAULT)), fe.gauges.keySet());

        create(RESEARCH);
        gauges.registerNew();
        gauges.registerNew();

        Assertions.assertEquals(Set.of(nodes(DEFAULT), aliveNodes(DEFAULT), nodes(RESEARCH), aliveNodes(RESEARCH)),
                fe.gauges.keySet());
    }

    /**
     * The FE offers no way to remove a metric, so the gauges outlive their warehouse. A new warehouse with the
     * same name has another id, and the gauges must count the nodes of the new one.
     */
    @Test
    public void aDroppedWarehouseReadsZeroAndANewOneWithItsNameReusesTheGauges() throws Exception {
        create(RESEARCH);
        long firstId = manager.getWarehouse(RESEARCH).getId();
        ComputeNode node = fe.addNode(1L, "cn-research", manager.getWarehouse(RESEARCH), true);
        gauges.registerNew();
        fe.nodes.remove(node);
        manager.dropWarehouse(new DropWarehouseStmt(false, RESEARCH));

        assertGauges(RESEARCH, 0, 0);
        gauges.registerNew();
        assertGauges(RESEARCH, 0, 0);

        create(RESEARCH);
        Assertions.assertNotEquals(firstId, manager.getWarehouse(RESEARCH).getId());
        fe.addNode(2L, "cn-research-new", manager.getWarehouse(RESEARCH), true);
        gauges.registerNew();
        assertGauges(RESEARCH, 1, 1);
        Assertions.assertEquals(4, fe.gauges.size());
    }

    @Test
    public void aFollowerPublishesTheWarehousesItReplayed() throws Exception {
        create(RESEARCH);
        fe.addNode(1L, "cn-research", manager.getWarehouse(RESEARCH), true);
        MultiWarehouseManager follower = new MultiWarehouseManager(fe);
        follower.initDefaultWarehouse();
        fe.replayInto(follower);
        fe.servingManager = follower;
        fe.activeLeader = false;

        gauges.registerNew();

        assertGauges(RESEARCH, 1, 1);
        assertGauges(DEFAULT, 0, 0);
    }

    /** A gauge that fails breaks the whole metrics response of the FE. */
    @Test
    public void withoutTheExtensionsManagerNothingIsPublishedAndTheGaugesStillAnswer() throws Exception {
        create(RESEARCH);
        fe.addNode(1L, "cn-research", manager.getWarehouse(RESEARCH), true);
        gauges.registerNew();

        fe.servingManager = null;
        assertGauges(RESEARCH, 0, 0);

        fe.gauges.clear();
        new WarehouseNodeGauges(fe).registerNew();
        Assertions.assertTrue(fe.gauges.isEmpty());
    }
}
