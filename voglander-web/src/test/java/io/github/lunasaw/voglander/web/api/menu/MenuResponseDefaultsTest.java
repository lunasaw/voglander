package io.github.lunasaw.voglander.web.api.menu;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.List;

import org.junit.jupiter.api.Test;

import io.github.lunasaw.voglander.manager.domaon.dto.MenuDTO;
import io.github.lunasaw.voglander.manager.domaon.dto.MenuMeta;
import io.github.lunasaw.voglander.web.assembler.MenuWebAssembler;

class MenuResponseDefaultsTest {
    private final MenuWebAssembler assembler = new MenuWebAssembler();

    @Test
    void partialMetadataPreservesListDefaultsAndOptionalFields() {
        var menu = menuWithOrder(23);
        var metadata = new MenuMeta();
        metadata.setActiveIcon("mdi:home");
        menu.setMeta(metadata);

        var result = assembler.toResp(menu).getMeta();

        assertAll(
            () -> assertEquals(23, result.getOrder()),
            () -> assertEquals(false, result.getHideInMenu()),
            () -> assertEquals(true, result.getKeepAlive()),
            () -> assertEquals(false, result.getAffixTab()),
            () -> assertEquals("mdi:home", result.getActiveIcon()),
            () -> assertNull(result.getBadge()),
            () -> assertNull(result.getAffixTabOrder()));
    }

    @Test
    void childOverridesIncludeExplicitFalseAndZeroWithoutChangingParentDefaults() {
        var parent = menuWithOrder(8);
        var child = menuWithOrder(42);
        var metadata = new MenuMeta();
        metadata.setOrder(0);
        metadata.setHideInMenu(true);
        metadata.setKeepAlive(false);
        metadata.setAffixTab(true);
        child.setMeta(metadata);
        parent.setChildren(List.of(child));

        var response = assembler.toRespList(List.of(parent)).get(0);
        var overrides = response.getChildren().get(0).getMeta();

        assertEquals(8, response.getMeta().getOrder());
        assertEquals(false, response.getMeta().getHideInMenu());
        assertEquals(true, response.getMeta().getKeepAlive());
        assertEquals(false, response.getMeta().getAffixTab());
        assertEquals(0, overrides.getOrder());
        assertEquals(true, overrides.getHideInMenu());
        assertEquals(false, overrides.getKeepAlive());
        assertEquals(true, overrides.getAffixTab());
    }

    private static MenuDTO menuWithOrder(int order) {
        var menu = new MenuDTO();
        menu.setMenuType(2);
        menu.setSortOrder(order);
        return menu;
    }
}
