package worldshell.fabric.mixin;

import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import worldshell.fabric.WorldshellFabric;

@Mixin(Mob.class)
abstract class MobMixin {
    @Inject(method = "setTarget", at = @At("HEAD"), cancellable = true)
    private void worldshell$keepAssignedTarget(LivingEntity target, CallbackInfo callback) {
        if (!WorldshellFabric.allowsTarget((Mob) (Object) this, target)) {
            callback.cancel();
        }
    }
}
