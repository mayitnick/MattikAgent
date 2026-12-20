package org.vaylorm.mattikagent.security;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DiscordAccessPolicyTest {
    @Test
    void разрешеныВсеУчастникиПриВключенномРежиме() {
        assertTrue(DiscordAccessPolicy.isAllowed(true, "1", null, List.of(), List.of()));
    }

    @Test
    void пустыеСпискиЗапрещаютДоступ() {
        assertFalse(DiscordAccessPolicy.isAllowed(false, "1", null, List.of(), List.of()));
    }

    @Test
    void доступПоIdПользователяНеЗависитОтРолей() {
        assertTrue(DiscordAccessPolicy.isAllowed(false, "1", null, List.of("1"), List.of()));
        assertFalse(DiscordAccessPolicy.isAllowed(false, "2", null, List.of("1"), List.of()));
    }

    @Test
    void доступПоIdИлиИмениРоли() {
        assertTrue(DiscordAccessPolicy.isAllowed(false, "1", List.of("123", "Admin"), List.of(), List.of("123")));
        assertTrue(DiscordAccessPolicy.isAllowed(false, "1", List.of("123", "Admin"), List.of(), List.of("Admin")));
        assertFalse(DiscordAccessPolicy.isAllowed(false, "1", List.of("123", "Admin"), List.of(), List.of("admin")));
        assertFalse(DiscordAccessPolicy.isAllowed(false, "1", List.of("456"), List.of(), List.of("123")));
    }
}
