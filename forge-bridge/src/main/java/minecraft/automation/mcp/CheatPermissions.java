package minecraft.automation.mcp;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Properties;

record CheatPermissions(boolean allowTestFixtures, boolean allowTestBlockWrites, boolean allowMeOutputTest,
                        boolean allowCreativeGive) {
    static final String FILE_NAME = "minecraft-automation-mcp-permissions.properties";
    private static final CheatPermissions DISABLED = new CheatPermissions(false, false, false, false);

    static void createDefaultFile(Path path) throws IOException {
        try {
            Files.writeString(path, """
                    # Changes take effect while Minecraft is running.
                    # Allow test fixtures that can create test items or blocks.
                    allowTestFixtures=false
                    # Allow set_test_block at the configured test coordinate.
                    allowTestBlockWrites=false
                    allowMeOutputTest=false
                    # Enable only with explicit user approval.
                    allowCreativeGive=false
                    """, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
        } catch (FileAlreadyExistsException ignored) {
            // Keep the user's configuration.
        }
    }

    static CheatPermissions read(Path path) {
        Properties properties = new Properties();
        try (var reader = Files.newBufferedReader(path)) {
            properties.load(reader);
        } catch (IOException | IllegalArgumentException exception) {
            return DISABLED;
        }
        return new CheatPermissions(
                "true".equals(properties.getProperty("allowTestFixtures")),
                "true".equals(properties.getProperty("allowTestBlockWrites")),
                "true".equals(properties.getProperty("allowMeOutputTest")),
                "true".equals(properties.getProperty("allowCreativeGive")));
    }

    boolean allows(Permission permission) {
        return switch (permission) {
            case TEST_FIXTURES -> allowTestFixtures;
            case CREATIVE_GIVE -> allowCreativeGive;
            case ME_OUTPUT_TEST -> allowMeOutputTest;
            case TEST_BLOCK_WRITES -> allowTestBlockWrites;
        };
    }

    static Permission requiredFor(String operation) {
        return switch (operation) {
            case "creative_give" -> Permission.CREATIVE_GIVE;
            case "me_output_test" -> Permission.ME_OUTPUT_TEST;
            case "set_test_block" -> Permission.TEST_BLOCK_WRITES;
            case "fission_test", "verify_tree_farm" -> Permission.TEST_FIXTURES;
            default -> null;
        };
    }

    enum Permission {
        CREATIVE_GIVE("allowCreativeGive"),
        ME_OUTPUT_TEST("allowMeOutputTest"),
        TEST_FIXTURES("allowTestFixtures"),
        TEST_BLOCK_WRITES("allowTestBlockWrites");

        final String key;

        Permission(String key) {
            this.key = key;
        }
    }
}
