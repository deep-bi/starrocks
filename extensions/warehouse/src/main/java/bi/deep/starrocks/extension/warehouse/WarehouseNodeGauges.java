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

import com.starrocks.system.ComputeNode;
import com.starrocks.warehouse.Warehouse;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Publishes how many nodes each warehouse has, registered and alive.
 *
 * <p>The FE offers no way to remove a metric, so a gauge outlives its warehouse. It keeps the name, not the id,
 * and looks the warehouse up on every scrape: after a drop it reads 0, and a new warehouse with the same name
 * goes on in the same series.
 */
final class WarehouseNodeGauges {
    /** Shown on the metrics endpoint with the FE's prefix: {@code starrocks_fe_warehouse_nodes}. */
    static final String NODES = "warehouse_nodes";
    static final String NODES_DESCRIPTION = "nodes registered in the warehouse, alive or not";

    /** Shown on the metrics endpoint with the FE's prefix: {@code starrocks_fe_warehouse_alive_nodes}. */
    static final String ALIVE_NODES = "warehouse_alive_nodes";
    static final String ALIVE_NODES_DESCRIPTION = "nodes registered in the warehouse that are alive";

    private final FeEnvironment env;
    /** The warehouse names that have their gauges. Names stay here after a drop, as the gauges do. */
    private final Set<String> published = new HashSet<>();

    WarehouseNodeGauges(FeEnvironment env) {
        this.env = env;
    }

    /**
     * Adds the gauges of every warehouse whose name has none yet. Call it from one thread.
     */
    void registerNew() {
        MultiWarehouseManager manager = env.servingManager();
        if (manager == null) {
            return;
        }
        for (String name : manager.getAllWarehouseNames()) {
            if (published.add(name)) {
                env.registerWarehouseGauge(NODES, NODES_DESCRIPTION, name, () -> nodesOf(name).size());
                env.registerWarehouseGauge(ALIVE_NODES, ALIVE_NODES_DESCRIPTION, name,
                        () -> nodesOf(name).stream().filter(ComputeNode::isAlive).count());
            }
        }
    }

    /**
     * Runs on every scrape. It must not throw: one gauge that does breaks the FE's whole metrics response.
     */
    private List<ComputeNode> nodesOf(String warehouseName) {
        MultiWarehouseManager manager = env.servingManager();
        Warehouse warehouse = manager == null ? null : manager.getWarehouseAllowNull(warehouseName);
        return warehouse == null ? List.of() : env.nodesOf(warehouse.getId());
    }
}
