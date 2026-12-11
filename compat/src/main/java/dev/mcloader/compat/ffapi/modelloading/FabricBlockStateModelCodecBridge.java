package dev.mcloader.compat.ffapi.modelloading;

import java.lang.reflect.Field;
import java.util.stream.Stream;

import com.mojang.datafixers.util.Either;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.DynamicOps;
import com.mojang.serialization.MapCodec;
import com.mojang.serialization.MapLike;
import com.mojang.serialization.RecordBuilder;

import net.minecraft.client.renderer.block.dispatch.BlockStateModel;
import net.minecraft.client.renderer.block.dispatch.SingleVariant;
import net.minecraft.client.resources.model.ModelBaker;
import net.minecraft.client.resources.model.ResolvableModel;
import net.neoforged.neoforge.client.model.block.CustomUnbakedBlockStateModel;

/**
 * 让 NeoForge 的 blockstate 变体编解码器同时认识 Fabric 的 {@code fabric:type} 自定义模型。
 *
 * <h2>问题</h2>
 * Fabric 的 {@code fabric-model-loading-api-v1} 里有个
 * {@code BlockStateModelUnbakedMixin}，它把 {@code BlockStateModel.Unbaked.CODEC}
 * **整个换成** Fabric 自己的 {@code CustomUnbakedBlockStateModelRegistry.MODEL_CODEC}。
 * 那个 codec 只认 {@code "fabric:type"} 这个键，NeoForge 的 {@code "type"} 分发被完全绕过。
 *
 * <p>后果（实测 dual103）：AE2 的 blockstate 是
 * <pre>{"variants": {"formed=true": {"type": "ae2:crafting_cube", "unit_type": "storage_1k"}}}</pre>
 * Fabric 的 codec 看到没有 {@code fabric:type}，就落到 {@code Variant.MAP_CODEC}，
 * 于是报 <em>No key model in MapLike[...]</em>。15 个 AE2 blockstate 全部加载失败，
 * 游戏里就是紫黑格（ME 玻璃线缆、1k/4k/16k/64k/256k 存储元件、驱动器、石英玻璃……）。
 *
 * <p>对照实验：把兼容层整个摘掉、纯 NeoForge 启动同一套 mod，
 * {@code Failed to load blockstate} 计数为 0。所以这不是 AE2 的 bug，是本层的。
 *
 * <h2>做法（与 ForgifiedFabricAPI 一致）</h2>
 * 不再"替换"，改成"串起来"：
 * <ul>
 *   <li>停用 Fabric 的 {@code BlockStateModelUnbakedMixin}（见
 *       {@code FabricMixinConfigBridge.DEFAULT_DISABLED_MIXIN_CLASSES}）；</li>
 *   <li>用 {@code @ModifyReturnValue} 包住 NeoForge 的
 *       {@code BlockStateModelHooks.makeSingleModelCodec()}：输入里出现 {@code fabric:type}
 *       就走 Fabric 的分发，否则原样交给 NeoForge。</li>
 * </ul>
 * 两条生态的自定义模型因此都能解析——这正是 FFAPI 的
 * {@code BlockStateModelHooksMixin} + {@code CustomUnbakedBlockStateModelRegistry.wrapMakeSingleModelCodec}
 * 在做的事，只是我们不改 fabric-api 的类，而是在工具侧包一层。
 */
public final class FabricBlockStateModelCodecBridge {

    /** Fabric 用来区分自定义模型的键；与 {@code CustomUnbakedBlockStateModelRegistry.TYPE_KEY} 一致。 */
    private static final String FABRIC_TYPE_KEY = "fabric:type";

    private static final String FABRIC_REGISTRY =
            "net.fabricmc.fabric.impl.client.model.loading.CustomUnbakedBlockStateModelRegistry";

    /** 反射拿到的 {@code CUSTOM_MODEL_MAP_CODEC}（Fabric 侧，private static）。 */
    private static MapCodec<Object> fabricCustomCodec;

    private FabricBlockStateModelCodecBridge() {}

    /**
     * 包住 NeoForge 的单模型 codec。
     *
     * @param original NeoForge 原本的 {@code MapCodec<Either<CustomUnbakedBlockStateModel, SingleVariant.Unbaked>>}
     */
    @SuppressWarnings("unchecked")
    public static MapCodec<Either<CustomUnbakedBlockStateModel, SingleVariant.Unbaked>> wrap(
            MapCodec<Either<CustomUnbakedBlockStateModel, SingleVariant.Unbaked>> original) {
        if (original == null) {
            return null;
        }
        return new ChainedCodec(original);
    }

    /**
     * 惰性取 Fabric 的 codec。
     *
     * <p>不能在这个类的静态初始化里取：{@code BlockStateModelHooks.makeSingleModelCodec()}
     * 可能比 fabric-api 的类更早被调用，那时 Fabric 的注册表类还没就绪。
     */
    @SuppressWarnings("unchecked")
    private static synchronized MapCodec<Object> fabricCodec() {
        if (fabricCustomCodec != null) {
            return fabricCustomCodec;
        }
        try {
            Class<?> registry = Class.forName(FABRIC_REGISTRY);
            Field field = registry.getDeclaredField("CUSTOM_MODEL_MAP_CODEC");
            field.setAccessible(true);
            fabricCustomCodec = (MapCodec<Object>) field.get(null);
        } catch (ReflectiveOperationException | RuntimeException e) {
            // 拿不到就退化成纯 NeoForge 行为：至少 NeoForge 的 mod 模型能解析。
            fabricCustomCodec = null;
        }
        return fabricCustomCodec;
    }

    /** 把 Fabric 的自定义模型包成 NeoForge 的自定义模型。两者都只是 {@code BlockStateModel.Unbaked}。 */
    private static final class Adapter implements CustomUnbakedBlockStateModel {
        private final BlockStateModel.Unbaked delegate;

        Adapter(BlockStateModel.Unbaked delegate) {
            this.delegate = delegate;
        }

        @Override
        public BlockStateModel bake(ModelBaker baker) {
            return delegate.bake(baker);
        }

        @Override
        public void resolveDependencies(ResolvableModel.Resolver resolver) {
            delegate.resolveDependencies(resolver);
        }

        /**
         * 只在 NeoForge 需要把模型**写回** JSON 时才会被调用（blockstate 是只读加载，运行期不会走到）。
         * 返回自身即可，避免为了一个不会用的路径再写一套序列化。
         */
        @Override
        public MapCodec<? extends CustomUnbakedBlockStateModel> codec() {
            return MapCodec.unit(this);
        }

        @Override
        public String toString() {
            return "MCLoaderFabricModel[" + delegate + "]";
        }
    }

    private static final class ChainedCodec
            extends MapCodec<Either<CustomUnbakedBlockStateModel, SingleVariant.Unbaked>> {

        private final MapCodec<Either<CustomUnbakedBlockStateModel, SingleVariant.Unbaked>> original;

        ChainedCodec(MapCodec<Either<CustomUnbakedBlockStateModel, SingleVariant.Unbaked>> original) {
            this.original = original;
        }

        @Override
        public <T> Stream<T> keys(DynamicOps<T> ops) {
            return Stream.concat(Stream.of(ops.createString(FABRIC_TYPE_KEY)), original.keys(ops));
        }

        @Override
        public <T> DataResult<Either<CustomUnbakedBlockStateModel, SingleVariant.Unbaked>> decode(
                DynamicOps<T> ops, MapLike<T> input) {
            if (input.get(ops.createString(FABRIC_TYPE_KEY)) != null) {
                MapCodec<Object> fabric = fabricCodec();
                if (fabric != null) {
                    return fabric.decode(ops, input).map(model -> {
                        if (model instanceof BlockStateModel.Unbaked unbaked) {
                            return Either.<CustomUnbakedBlockStateModel, SingleVariant.Unbaked>left(new Adapter(unbaked));
                        }
                        throw new IllegalStateException("Fabric model is not a BlockStateModel.Unbaked: " + model);
                    });
                }
            }
            return original.decode(ops, input);
        }

        @Override
        public <T> RecordBuilder<T> encode(Either<CustomUnbakedBlockStateModel, SingleVariant.Unbaked> input,
                DynamicOps<T> ops, RecordBuilder<T> prefix) {
            return original.encode(input, ops, prefix);
        }

        @Override
        public String toString() {
            return "MCLoaderChainedBlockStateModelCodec[" + original + "]";
        }
    }
}
