package dev.mcloader.compat.mixin;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Mixin 配置桥的自测。用假 sink 记录调用，不需要启动 Mixin/FML。
 */
public final class BridgeTest {

    private static int passed;
    private static int failed;

    public static void main(String[] args) {
        parsing();
        environmentFiltering();
        errorPaths();
        wideners();

        System.out.println();
        System.out.println(passed + " passed, " + failed + " failed");
        if (failed > 0) {
            System.exit(1);
        }
    }

    private static void parsing() {
        var mod = mod("example", """
                {
                  "schemaVersion": 1,
                  "id": "example",
                  "accessWidener": "example.accesswidener",
                  "mixins": [
                    "example.mixins.json",
                    { "config": "example-client.mixins.json", "environment": "client" },
                    { "config": "example-server.mixins.json", "environment": "server" }
                  ]
                }
                """)
                .put("example.mixins.json", cfg("common"))
                .put("example-client.mixins.json", cfg("client"))
                .put("example-server.mixins.json", cfg("server"))
                .put("example.accesswidener", "accessWidener v2 official\n".getBytes(StandardCharsets.UTF_8))
                .build();

        var metadata = FabricModParser.parse(mod);
        check("mod id", "example".equals(metadata.modId()));
        check("aw path", "example.accesswidener".equals(metadata.accessWidener()));
        check("three mixin entries", metadata.mixins().size() == 3);
        check("string entry is universal", metadata.mixins().get(0).environment() == Env.UNIVERSAL);
        check("object entry env", metadata.mixins().get(1).environment() == Env.CLIENT);
        check("config name", "example-client.mixins.json".equals(metadata.mixins().get(1).config()));

        try {
            FabricModParser.parse("bad", "{\"mixins\":[{\"config\":\"a\",\"environment\":\"moon\"}]}");
            check("invalid environment rejected", false);
        } catch (IllegalArgumentException e) {
            check("invalid environment rejected", true);
        }
    }

    private static void environmentFiltering() {
        var mods = List.of(exampleMod());

        var clientSink = new RecordingSink();
        var clientResult = FabricMixinConfigBridge.apply(mods, clientSink, Env.CLIENT);
        check("client registers 2 configs", clientResult.registered().size() == 2);
        check("client gets universal + client",
                clientSink.configs.contains("common.mixins.json") && clientSink.configs.contains("client.mixins.json"));
        check("client skips server config", !clientSink.configs.contains("server.mixins.json"));
        check("client records mod id", clientSink.modIds.contains("example"));
        check("client no errors", clientResult.errors().isEmpty());

        var serverSink = new RecordingSink();
        var serverResult = FabricMixinConfigBridge.apply(mods, serverSink, Env.SERVER);
        check("server registers 2 configs", serverResult.registered().size() == 2);
        check("server gets universal + server",
                serverSink.configs.contains("common.mixins.json") && serverSink.configs.contains("server.mixins.json"));
        check("server skips client config", !serverSink.configs.contains("client.mixins.json"));

        try {
            FabricMixinConfigBridge.apply(mods, new RecordingSink(), Env.UNIVERSAL);
            check("universal side rejected", false);
        } catch (IllegalArgumentException e) {
            check("universal side rejected", true);
        }
    }

    private static void errorPaths() {
        var missing = mod("broken", """
                {"id":"broken","mixins":["gone.mixins.json"]}
                """).build();
        var result = FabricMixinConfigBridge.apply(List.of(missing), new RecordingSink(), Env.CLIENT);
        check("missing config reported", result.errors().size() == 1 && result.registered().isEmpty());

        // 两个 mod 声明同一个 config：只注册一次
        var sharedA = mod("a", "{\"id\":\"a\",\"mixins\":[\"shared.mixins.json\"]}")
                .put("shared.mixins.json", cfg("shared")).build();
        var sharedB = mod("b", "{\"id\":\"b\",\"mixins\":[\"shared.mixins.json\"]}")
                .put("shared.mixins.json", cfg("shared")).build();
        var dedup = FabricMixinConfigBridge.apply(List.of(sharedA, sharedB), new RecordingSink(), Env.CLIENT);
        check("shared config registered once", dedup.registered().size() == 1 && dedup.errors().isEmpty());

        var badJson = mod("bad", "not json").build();
        var badResult = FabricMixinConfigBridge.apply(List.of(badJson), new RecordingSink(), Env.CLIENT);
        check("bad metadata reported", badResult.errors().size() == 1);

        var throwing = new MixinConfigSink() {
            @Override
            public void register(String configName, byte[] content, String modId) {
                throw new IllegalStateException("boom");
            }
        };
        var failed = FabricMixinConfigBridge.apply(List.of(exampleMod()), throwing, Env.CLIENT);
        check("sink failure reported", failed.errors().size() == 2 && failed.registered().isEmpty());
    }

    private static void wideners() {
        var mods = List.of(exampleMod());
        var found = FabricMixinConfigBridge.wideners(mods, Env.CLIENT);
        check("one widener found", found.size() == 1);
        check("widener content", new String(found.get(0).content(), StandardCharsets.UTF_8)
                .startsWith("accessWidener v2 official"));

        var missing = mod("nowaw", "{\"id\":\"nowaw\",\"accessWidener\":\"gone.aw\"}").build();
        var empty = FabricMixinConfigBridge.wideners(List.of(missing), Env.CLIENT);
        check("missing widener returns empty marker", empty.size() == 1 && empty.get(0).content().length == 0);

        check("sink implementation type", MixinConfigSink.class.isAssignableFrom(FmlMixinConfigSink.class));
    }

    // ------------------------------------------------------------ helpers

    private static FabricMod.Builder mod(String id, String metadata) {
        return FabricMod.builder(id).put("fabric.mod.json", metadata.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] cfg(String name) {
        return ("{\"package\":\"test\",\"mixins\":[\"" + name + "\"]}").getBytes(StandardCharsets.UTF_8);
    }

    private static FabricMod exampleMod() {
        return mod("example", """
                {
                  "id": "example",
                  "accessWidener": "example.accesswidener",
                  "mixins": [
                    "common.mixins.json",
                    { "config": "client.mixins.json", "environment": "client" },
                    { "config": "server.mixins.json", "environment": "server" }
                  ]
                }
                """)
                .put("common.mixins.json", cfg("common"))
                .put("client.mixins.json", cfg("client"))
                .put("server.mixins.json", cfg("server"))
                .put("example.accesswidener", "accessWidener v2 official\n".getBytes(StandardCharsets.UTF_8))
                .build();
    }

    private static final class RecordingSink implements MixinConfigSink {
        final List<String> configs = new ArrayList<>();
        final List<String> modIds = new ArrayList<>();

        @Override
        public void register(String configName, byte[] content, String modId) {
            configs.add(configName);
            modIds.add(modId);
        }
    }

    private static void check(String what, boolean condition) {
        if (condition) {
            passed++;
        } else {
            failed++;
            System.out.println("FAIL  " + what);
        }
    }
}
