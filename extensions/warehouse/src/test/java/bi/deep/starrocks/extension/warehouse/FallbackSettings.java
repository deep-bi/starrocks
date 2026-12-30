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

import java.util.Properties;

/**
 * Installs the two fallback settings as a fe.conf with both keys would, also for tests outside this package.
 */
public final class FallbackSettings {

    private FallbackSettings() {
    }

    public static void install(boolean compaction, boolean background) {
        Properties conf = new Properties();
        conf.setProperty(WarehouseExtensionSettings.KEY_ENABLED, "true");
        conf.setProperty(WarehouseExtensionSettings.KEY_COMPACTION_FALLBACK, String.valueOf(compaction));
        conf.setProperty(WarehouseExtensionSettings.KEY_BACKGROUND_FALLBACK, String.valueOf(background));
        WarehouseExtensionSettings.install(WarehouseExtensionSettings.fromProperties(conf));
    }

    public static void reset() {
        WarehouseExtensionSettings.install(WarehouseExtensionSettings.defaults());
    }
}
