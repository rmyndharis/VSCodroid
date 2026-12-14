plugins { id("com.android.asset-pack") }
assetPack {
    packName.set("toolchain_copilot")
    dynamicDelivery { deliveryType.set("on-demand") }
}
