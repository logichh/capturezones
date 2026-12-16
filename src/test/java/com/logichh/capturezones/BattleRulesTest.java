package com.logichh.capturezones;

import java.util.HashSet;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.bukkit.configuration.file.YamlConfiguration;
import static org.junit.jupiter.api.Assertions.*;

class BattleRulesTest {
    @Test void durations() {
        assertEquals(5401, BattleRules.seconds("1h30m1s"));
        assertEquals(0, BattleRules.seconds("0s"));
        assertEquals(180, BattleRules.seconds("3M"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "-1h", "30", "s", "20t", "1mxyz", "999999999h", "1.5h"})
    void badDurationFails(String input) {
        assertThrows(IllegalArgumentException.class, () -> BattleRules.seconds(input));
    }

    @Test void continueRequiresHolder() {
        assertEquals(7, BattleRules.contested("CONTINUE", 7, 1, false));
        assertEquals(8, BattleRules.contested("CONTINUE", 7, 1, true));
        assertEquals(0, BattleRules.contested("CONTINUE", 0, 1, false));
    }

    @Test void contestedProgress() {
        assertEquals(8, BattleRules.contested("PAUSE", 8, 1, true));
        assertEquals(0, BattleRules.contested("RESET", 8, 1, true));
        assertEquals(2, BattleRules.contested("DECAY", 8, 6, true));
        assertEquals(0, BattleRules.contested("DECAY", 2, 6, true));
    }

    @Test void awardsAreConserved() {
        for (int count = 1; count <= 50; count++) {
            long total = 0;
            for (int index = 0; index < count; index++) total += BattleRules.share(1001, count, index);
            assertEquals(1001, total);
        }
    }

    @Test void territoryRequiresUniqueMajority() {
        assertFalse(TerritoryManager.validThreshold(1, 1));
        assertFalse(TerritoryManager.validThreshold(4, 2));
        assertFalse(TerritoryManager.validThreshold(3, 4));
        assertTrue(TerritoryManager.validThreshold(3, 2));
        assertTrue(TerritoryManager.validThreshold(3, 3));
    }

    @Test void restorationCoversCuboidExactlyOnce() {
        var bounds = new RollbackManager.Bounds(-17, -64, -5, 23, 8, 10);
        var positions = new HashSet<RollbackManager.Pos>();
        for (int i = 0; i < bounds.size(); i++) assertTrue(positions.add(bounds.at(i)));
        assertEquals(1840, positions.size());
        assertEquals(new RollbackManager.Pos(5, -57, 4), bounds.at(1839));
        assertNotEquals(bounds.at(0).chunk(), bounds.at(1839).chunk());
    }

    @Test void optionalFeaturesAndSafeguards() throws Exception {
        var global = yaml("config.yml");
        var zone = yaml("zone-template.yml");
        assertEquals("PAUSE", global.getString("koth.gameplay.contested-behavior"));
        for (String setting : List.of("koth.recurring.enabled","koth.gameplay.team-mode","territories.enabled"))
            assertEquals(false, global.get(setting));
        assertEquals(false, zone.get("rollback.enabled"));
        assertEquals("CHANGES", zone.get("rollback.mode"));
        for (var value : zone.getConfigurationSection("rollback.protection").getValues(false).values())
            assertEquals(true, value);
        assertEquals(false, zone.get("capture-conditions.leave-decay.enabled"));
    }

    @Test void releaseMetadata() throws Exception {
        var plugin = yaml("plugin.yml");
        assertEquals("1.3.0", plugin.getString("version"));
        for (String key : List.of("snapshot","territory","rollback","validate"))
            assertEquals("op", plugin.getString("permissions.capturezones.admin." + key + ".default"));
        for (String path : List.of("LICENSE", "LICENSES/Apache-2.0.txt", "LICENSES/bStats-MIT.txt", "THIRD-PARTY-NOTICES.md"))
            assertNotNull(getClass().getResource("/META-INF/" + path));
    }

    private YamlConfiguration yaml(String path) throws Exception {
        var result = new YamlConfiguration();
        result.load(new java.io.File(getClass().getResource("/" + path).toURI()));
        return result;
    }
}
