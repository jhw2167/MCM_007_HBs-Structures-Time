package com.holybuckets.structures;

import com.holybuckets.structures.client.CommonClassClient;
import net.minecraftforge.api.distmarker.Dist;
import net.minecraftforge.api.distmarker.OnlyIn;

@OnlyIn(Dist.CLIENT)
public class StructuresOverTimeMainForgeClient {


    public static void clientInitializeForge() {
        CommonClassClient.initClient();
    }


}
