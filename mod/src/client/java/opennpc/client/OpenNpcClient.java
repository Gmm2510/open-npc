package opennpc.client;

import net.fabricmc.api.ClientModInitializer;
import net.minecraft.client.renderer.entity.EntityRendererProvider;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.entity.EntityType;
import opennpc.OpenNpc;
import opennpc.entity.CompanionEntity;

public class OpenNpcClient implements ClientModInitializer {
	@Override
	public void onInitializeClient() {
		registerRenderer(OpenNpc.COMPANION, CompanionRenderer::new);
	}

	// How a mod tells the game what draws its entity differs by version, so it is looked up by name: Fabric's
	// EntityRendererRegistry.register(type, renderer) up to 26.3; from 26.4, where that is gone, the game's own registry of
	// entity renderers (BuiltInClientRegistries.ENTITY_RENDERER), under the entity type's id.
	@SuppressWarnings({"unchecked", "rawtypes"})
	private static void registerRenderer(EntityType<CompanionEntity> type, EntityRendererProvider<CompanionEntity> renderer) {
		try {
			Class<?> fabric;
			try {
				fabric = Class.forName("net.fabricmc.fabric.api.client.rendering.v1.EntityRendererRegistry");
			} catch (ClassNotFoundException gone) {
				Registry renderers = (Registry) Class.forName("net.minecraft.client.core.registries.BuiltInClientRegistries").getField("ENTITY_RENDERER").get(null);
				ResourceKey registry = (ResourceKey) Class.forName("net.minecraft.client.core.registries.ClientRegistries").getField("ENTITY_RENDERER").get(null);
				Registry.register(renderers, ResourceKey.create(registry, BuiltInRegistries.ENTITY_TYPE.getKey(type)), renderer);
				return;
			}
			fabric.getMethod("register", EntityType.class, EntityRendererProvider.class).invoke(null, type, renderer);
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException(e);
		}
	}
}
