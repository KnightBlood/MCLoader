/*
 * Copyright (c) 2016, 2017, 2018, 2019 FabricMC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package dev.mcloader.compat.ffapi.creativetab;

import java.util.List;

import net.fabricmc.fabric.api.client.creativetab.v1.FabricCreativeModeInventoryScreen;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.gui.screens.inventory.CreativeModeInventoryScreen;
import net.minecraft.client.gui.screens.inventory.CreativeModeInventoryScreen.ItemPickerMenu;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.CreativeModeTab;
import net.neoforged.neoforge.client.gui.CreativeTabsScreenPage;

/**
 * 用 NeoForge 自己的分页实现 {@link FabricCreativeModeInventoryScreen}。
 *
 * <h2>这不是"补一个缺失接口"，而是替换一套重复实现</h2>
 * {@code fabric-creative-tab-api-v1} 原本自带一套客户端分页
 * （{@code net.fabricmc.fabric.mixin.creativetab.client.CreativeModeInventoryScreenMixin}
 * + {@code FabricCreativeGuiComponents}）。那套实现假定 {@code CreativeModeTabs.tabs()}
 * 就是全部页签、页号由它自己的静态 {@code currentPage} 决定；NeoForge 把
 * {@code CreativeModeInventoryScreen} 改成了 {@code pages}/{@code currentPage} 的形态，
 * 两者语义不一致，实测后果是：
 * <ul>
 *   <li>窗口上方有 NeoForge 的翻页箭头，窗口右上角又多出 Fabric 的一套；</li>
 *   <li>Fabric 的 {@code extractTabButton}/{@code checkTabClicked}/{@code selectTab} 注入
 *       以它自己的 {@code currentPage}（永远是 0）判断"是否可见"，
 *       于是 NeoForge 第 2 页上的 mod 页签渲染被 cancel、点击返回 false —— 页签看得见入口也点不动。</li>
 * </ul>
 *
 * <p>因此 {@link dev.mcloader.compat.mixin.FabricMixinConfigBridge#DEFAULT_DISABLED_MIXIN_CLASSES}
 * 把 Fabric 那三处（客户端分页 mixin、{@code CreativeModeTabsMixin}、{@code CreativeModeTabAccessor}）
 * 让位给 NeoForge；本类再把 {@code FabricCreativeModeInventoryScreen} 的能力按 NeoForge 的
 * {@code pages} 语义补回来，行为与 ForgifiedFabricAPI 的
 * {@code vendor/ffapi/fabric-creative-tab-api-v1/.../CreativeModeInventoryScreenMixin} 一致。
 *
 * <p>与 FFAPI 的差异只有一处：FFAPI 没有实现 {@code getCurrentPage()}，接口 default 会抛
 * {@code AssertionError("Implemented by mixin")}；这里按 {@code pages} 的位置补上，
 * 免得调用方踩到断言。
 */
@Mixin(CreativeModeInventoryScreen.class)
public abstract class CreativeModeInventoryScreenMixin extends AbstractContainerScreen<ItemPickerMenu>
        implements FabricCreativeModeInventoryScreen {

    @Shadow
    private static CreativeModeTab selectedTab;

    @Shadow
    @Final
    private List<CreativeTabsScreenPage> pages;

    @Shadow
    private CreativeTabsScreenPage currentPage;

    public CreativeModeInventoryScreenMixin(ItemPickerMenu menu, Inventory inventory, Component title) {
        super(menu, inventory, title);
    }

    @Override
    public boolean switchToPage(int page) {
        if (page < 0 || page >= this.pages.size()) {
            return false;
        }

        CreativeTabsScreenPage oldPage = this.currentPage;
        self().setCurrentPage(this.pages.get(page));
        return oldPage != this.currentPage;
    }

    @Override
    public boolean switchToNextPage() {
        return switchToPage(Math.min(this.pages.indexOf(this.currentPage) + 1, this.pages.size() - 1));
    }

    @Override
    public boolean switchToPreviousPage() {
        return switchToPage(Math.max(this.pages.indexOf(this.currentPage) - 1, 0));
    }

    @Override
    public int getCurrentPage() {
        return Math.max(this.pages.indexOf(this.currentPage), 0);
    }

    @Override
    public int getPageCount() {
        return this.pages.size();
    }

    @Override
    public List<CreativeModeTab> getTabsOnPage(int page) {
        if (page < 0 || page >= this.pages.size()) {
            return List.of();
        }

        return this.pages.get(page).getVisibleTabs();
    }

    @Override
    public int getPage(CreativeModeTab tab) {
        for (int i = 0; i < this.pages.size(); i++) {
            if (this.pages.get(i).getVisibleTabs().contains(tab)) {
                return i;
            }
        }

        return -1;
    }

    @Override
    public boolean hasAdditionalPages() {
        return this.pages.size() > 1;
    }

    @Override
    public CreativeModeTab getSelectedTab() {
        return selectedTab;
    }

    @Override
    public boolean setSelectedTab(CreativeModeTab tab) {
        if (selectedTab == tab) {
            return false;
        }

        int page = getPage(tab);

        // 页签不在当前页时先翻页，否则 selectTab 之后画面还停在不含它的那一页。
        if (page >= 0 && page != getCurrentPage()) {
            switchToPage(page);
        }

        invokeSelectTab(tab);
        return true;
    }

    /**
     * 目标类里的 {@code selectTab} 是 private。
     *
     * <p>Fabric 自己的 mixin 用 {@code @Shadow protected abstract} 影子声明它，
     * 由 javac 编成 {@code invokevirtual}；private 方法只能走 {@code invokespecial}，
     * 一旦真的被调用就会 {@code IllegalAccessError}。这条路径只在第三方 mod 主动调
     * {@code setSelectedTab} 时才会走到，启动期测不出来，属于典型的埋雷，
     * 所以这里改成反射：行为与 {@code selectTab} 完全一致（会刷新物品列表），
     * 又不依赖 opcode 的运气。手法与 {@code ServerPlayerMixin} 反射
     * {@code SimpleMenuProvider.menuConstructor} 相同。
     */
    private void invokeSelectTab(CreativeModeTab tab) {
        try {
            var method = CreativeModeInventoryScreen.class.getDeclaredMethod("selectTab", CreativeModeTab.class);
            method.setAccessible(true);
            method.invoke(self(), tab);
        } catch (ReflectiveOperationException | RuntimeException e) {
            // 退化成"只改选中项"：至少状态是对的，画面下次 init 时会跟上。
            selectedTab = tab;
        }
    }

    private CreativeModeInventoryScreen self() {
        return (CreativeModeInventoryScreen) (Object) this;
    }
}
