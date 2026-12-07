package com.oktsas.onekeytosetaserver.futures;

import com.oktsas.onekeytosetaserver.OneKeyToSetAServer;
import net.minecraft.world.item.ItemStack;
import net.minecraftforge.fml.ModList;

import java.lang.reflect.Method;
import java.util.List;

/**
 * Optional Create integration: turn a list of stacks into a Create package.
 *
 * <p>Everything goes through reflection and the class is only resolved when
 * {@code ModList.get().isLoaded("create")} says the mod is there, so a plain Forge server never loads a
 * Create type. Same pattern as {@code CuriosBridge}: the bridge is the only place that knows the foreign
 * class name, and every failure degrades to {@link ItemStack#EMPTY} instead of throwing.</p>
 *
 * <p>The method it wants is
 * {@code com.simibubi.create.content.logistics.box.PackageItem.containing(java.util.List)}.</p>
 */
public final class CreatePackageBridge {

    private static final String PACKAGE_ITEM = "com.simibubi.create.content.logistics.box.PackageItem";

    /** Resolved method, cached after the first probe. */
    private static Method containing;
    /** True once {@link #probe()} ran (either way). */
    private static boolean probed;
    /** True when Create is loaded and the method is usable. */
    private static boolean usable;

    private CreatePackageBridge() {
    }

    /** Whether a package can be built right now; the answer is cached after the first call. */
    public static boolean available() {
        probe();
        return usable;
    }

    /**
     * Wraps {@code contents} in a Create package.
     *
     * @return the package, or {@link ItemStack#EMPTY} when Create is missing, the reflective call failed or
     *         the contents are empty
     */
    public static ItemStack packageOf(List<ItemStack> contents) {
        if (contents == null || contents.isEmpty()) {
            return ItemStack.EMPTY;
        }
        probe();
        if (!usable || containing == null) {
            return ItemStack.EMPTY;
        }
        try {
            Object result = containing.invoke(null, contents);
            if (result instanceof ItemStack stack && !stack.isEmpty()) {
                return stack;
            }
            return ItemStack.EMPTY;
        } catch (Throwable t) {
            OneKeyToSetAServer.LOGGER.warn("[Futures] Create package creation failed, falling back to plain "
                    + "mail: {}", t.toString());
            return ItemStack.EMPTY;
        }
    }

    private static synchronized void probe() {
        if (probed) {
            return;
        }
        probed = true;
        usable = false;
        try {
            if (!ModList.get().isLoaded("create")) {
                return;
            }
            Class<?> packageItem = Class.forName(PACKAGE_ITEM);
            Method method = packageItem.getMethod("containing", List.class);
            if (!java.lang.reflect.Modifier.isStatic(method.getModifiers())) {
                OneKeyToSetAServer.LOGGER.warn("[Futures] {}.containing is not static, Create packages disabled",
                        PACKAGE_ITEM);
                return;
            }
            containing = method;
            usable = true;
            OneKeyToSetAServer.LOGGER.info("[Futures] Create detected: physical delivery will use packages");
        } catch (ClassNotFoundException e) {
            OneKeyToSetAServer.LOGGER.info("[Futures] Create package class not found, physical delivery mails "
                    + "items one stack at a time");
        } catch (Throwable t) {
            OneKeyToSetAServer.LOGGER.warn("[Futures] could not hook Create packages, physical delivery falls "
                    + "back to plain mail", t);
        }
    }
}
