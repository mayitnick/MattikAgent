package org.vaylorm.mattikagent.documentation;

import java.net.URI;
import java.util.List;

/** Only maintainer-published pages; a model cannot supply an address or extend this list. */
public final class DocumentationCatalog {
    private DocumentationCatalog() {}

    public record Source(String id, String plugin, URI url, String title, String docVersion,
                         String aliases, String keywords, String note) {}
    private static Source source(String id, String plugin, String url, String title, String version,
                                 String aliases, String keywords, String note) {
        return new Source(id, plugin, URI.create(url), title, version, aliases, keywords, note);
    }

    public static final List<Source> SOURCES = List.of(
        source("ei.permissions", "ExecutableItems",
            "https://splugins.net/docs/executableitems/commands-and-permissions",
            "ExecutableItems commands and permissions", "rolling; installed version not verified",
            "ei executableitems sscore score", "permission permissions denied node item use access command give reload cooldown bypass ei.item ei.nocd право права разрешение разрешения пермишен доступ выдача нет прав",
            "The item-use permission is ei.item.{id}; replace {id} with the actual item ID. ei.nocd.{id} bypasses that item's cooldown, which is not the same permission. Use the narrow item node rather than a wildcard when only one item is intended. This is a catalog fact, not a live check of the installed plugin."),
        source("ei.activators", "ExecutableItems",
            "https://splugins.net/docs/executableitems/configurations/activator-configuration/activators-features",
            "ExecutableItems activator configuration", "rolling; installed version not verified",
            "ei executableitems score", "activator cooldown cooldownfeatures trigger detailedslots playercommands targetcommands cancelEvent sneak right click пкм активация кулдаун откат слот рука команды",
            "The activator defines event, slot, commands, conditions and cooldown. Pattern from local EI 7.26.7.26 test of a right-click effect: option PLAYER_RIGHT_CLICK; detailedSlots: [-1] (main hand in that test); usageModification: 0 with unlimited item usage; cooldownFeatures.cooldown in seconds when isCooldownInTicks is false; playerCommands: [minecraft:effect give %player% minecraft:night_vision 15 0 true]. The amplifier starts at zero (I = 0), duration is in seconds. Use requested values, not the example values. HOLD/NO_HOLD is a different mechanic. Confirm these version-sensitive keys against a relevant installed item or current docs; a matching example is enough to start."),
        source("ei.items", "ExecutableItems",
            "https://splugins.net/docs/executableitems/configurations/item-configuration/item-features",
            "ExecutableItems item configuration", "rolling; installed version not verified",
            "ei executableitems", "item yaml material lore name drop glow usage stack owner death enchantment config предмет описание свечение выпадение смерть стаки",
            "Item-level settings include presentation and use restrictions; consult this reference for exact keys and feature availability. A valid YAML document does not establish a valid EI item."),
        source("ei.general", "ExecutableItems",
            "https://splugins.net/docs/executableitems/configurations/general-configuration",
            "ExecutableItems general configuration", "rolling; installed version not verified",
            "ei executableitems score", "global config yml backup debug reload worlds configuration spectator настройки конфиг миры резервная копия отладка",
            "Server-wide EI settings are documented here, distinct from individual item configurations."),
        source("score.conditions", "SCore",
            "https://splugins.net/docs/tools-for-all-plugins-score/custom-conditions/player-and-target-conditions",
            "SCore player and target conditions", "rolling; installed version not verified",
            "score ei executableitems", "conditions playerconditions targetconditions ifsneaking ifnotsneaking ifHasPermission shift sneak target player condition приседание шифт условие условия разрешение",
            "For a player's sneaking state check the documented ifSneaking/ifNotSneaking settings under playerConditions. The SCore reference describes the shared condition fields; check the active plugin version."),
        source("skript.effects", "Skript",
            "https://docs.skriptlang.org/effects.html", "Skript effects reference", "rolling current Skript docs",
            "skript sk", "effect syntax message potion actionbar sound particle command delay reload spawn script эффект синтаксис сообщение частицы скрипт",
            "Official effect syntax index; individual entries specify supported versions and examples. Compare the installed Skript release before applying syntax."),
        source("skript.expressions", "Skript",
            "https://docs.skriptlang.org/expressions.html", "Skript expressions reference", "rolling current Skript docs",
            "skript sk", "expression expression syntax data variable number time location item property value скрипт выражение переменная значение",
            "Official expression index, including accepted forms, return types and version information."),
        source("skript.events", "Skript",
            "https://docs.skriptlang.org/events.html", "Skript events reference", "rolling current Skript docs",
            "skript sk", "event trigger click join quit death damage command script syntax событие скрипт вход смерть урон",
            "Official event syntax and availability; use the installed version and enabled addons when validating."),
        source("skript.conditions", "Skript",
            "https://docs.skriptlang.org/conditions.html", "Skript conditions reference", "rolling current Skript docs",
            "skript sk", "condition if compare contains range permission syntax условие сравнение скрипт",
            "Official condition syntax and version requirements."),
        source("denizen.commands", "Denizen",
            "https://meta.denizenscript.com/Docs/Commands", "Denizen command meta reference", "rolling current meta documentation",
            "denizen denizencore depenizen", "command tag mechanism adjust narrate script flag define npc denizen синтаксис команда механизм",
            "Denizen command meta entries include syntax, usage and related tags. Check script version and any addon requirements."),
        source("denizen.tags", "Denizen",
            "https://meta.denizenscript.com/Docs/Tags", "Denizen tag meta reference", "rolling current meta documentation",
            "denizen denizencore depenizen", "tag tags PlayerTag EntityTag NPCTag ItemTag LocationTag read return player name velocity flag тэг тег данные",
            "Read object data through documented tags. Use an exact public tag identifier, e.g. EntityTag.velocity, as the optional symbol to read a focused reference."),
        source("denizen.mechanisms", "Denizen",
            "https://meta.denizenscript.com/Docs/Mechanisms", "Denizen mechanism meta reference", "rolling current meta documentation",
            "denizen denizencore depenizen", "mechanism mechanisms adjust EntityTag NPCTag PlayerTag property velocity equipment health настройка механизм",
            "Mechanisms change object state via adjust or properties. Use optional symbol for the exact documented mechanism, e.g. EntityTag.velocity."),
        source("denizen.events", "Denizen",
            "https://meta.denizenscript.com/Docs/Events", "Denizen world script event reference", "rolling current meta documentation",
            "denizen denizencore depenizen", "event trigger on after player clicks death entity spawn context determine world событие триггер",
            "Events specify supported event lines, contexts, switches, and determinations. Use a public event name as the optional symbol."),
        source("denizen.languages", "Denizen",
            "https://meta.denizenscript.com/Docs/Languages", "Denizen language and script container explanations", "rolling current meta documentation",
            "denizen denizencore depenizen", "language script container world task interact command flag yaml queue tag definition variables script type язык скрипт контейнер",
            "Official language explanations cover script containers, definitions, flags, queue and tag semantics."),
        source("mythic.mechanics", "MythicMobs",
            "https://wiki.mythiccraft.io/mythicmobs/Skills/Mechanics", "MythicMobs skill mechanics", "rolling; installed version not verified",
            "mythicmobs mythic mm", "skill mechanic targeter trigger damage aura effect mob boss ability мифик моб навык механика скилл",
            "Official mechanics reference for MythicMobs skills; parameters depend on the mechanic and release."),
        source("luckperms.permissions", "LuckPerms",
            "https://raw.githubusercontent.com/LuckPerms/wiki/master/pages/Permission-Commands.md",
            "LuckPerms official wiki permission commands", "official wiki master; rolling",
            "luckperms lp", "permission permissions grant node user group context set unset check temporary права разрешение группа доступ",
            "LuckPerms distinguishes user/group permission nodes and contexts; use the exact permission node documented by the target plugin. The official command reference explains set, unset, check and temporary permissions."),
        source("paper.development", "Paper",
            "https://docs.papermc.io/paper/dev/", "Paper development reference", "rolling current Paper docs",
            "paper papermc bukkit spigot purpur", "api plugin yaml commands events scheduler folia data component recipes config adventure разработка плагин конфиг событие",
            "Official Paper developer documentation index. Confirm the target API version before using version-sensitive methods.")
    );

    public static Source byId(String id) {
        return SOURCES.stream().filter(s -> s.id().equals(id)).findFirst().orElse(null);
    }
}
