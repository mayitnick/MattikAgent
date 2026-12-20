package org.vaylorm.mattikagent.tools.impl;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import net.md_5.bungee.api.chat.BaseComponent;
import org.bukkit.Bukkit;
import org.bukkit.Server;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.conversations.Conversation;
import org.bukkit.conversations.ConversationAbandonedEvent;
import org.bukkit.permissions.Permission;
import org.bukkit.permissions.PermissionAttachment;
import org.bukkit.permissions.PermissionAttachmentInfo;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.*;

/**
 * Обертка над ConsoleCommandSender для перехвата вывода консоли при выполнении команд.
 */
public class CapturingConsoleSender implements ConsoleCommandSender {

    private final ConsoleCommandSender delegate = Bukkit.getConsoleSender();
    private final List<String> output = Collections.synchronizedList(new ArrayList<>());
    private final CommandSender.Spigot spigotWrapper = new CommandSender.Spigot() {
        @Override
        public void sendMessage(@NotNull BaseComponent component) {
            capture(component.toPlainText());
        }

        @Override
        public void sendMessage(@NotNull BaseComponent... components) {
            StringBuilder sb = new StringBuilder();
            for (BaseComponent c : components) {
                if (c != null) sb.append(c.toPlainText());
            }
            capture(sb.toString());
        }
    };

    public List<String> getOutput() {
        synchronized (output) {
            return new ArrayList<>(output);
        }
    }

    public String getOutputJoined() {
        synchronized (output) {
            return String.join("\n", output).trim();
        }
    }

    private void capture(String text) {
        if (text != null && !text.isBlank()) {
            output.add(text);
        }
        delegate.sendMessage(text);
    }

    @Override
    public void sendMessage(@NotNull String message) {
        capture(message);
    }

    @Override
    public void sendMessage(@NotNull String... messages) {
        for (String m : messages) {
            capture(m);
        }
    }

    @Override
    public void sendMessage(@Nullable UUID sender, @NotNull String message) {
        capture(message);
    }

    @Override
    public void sendMessage(@Nullable UUID sender, @NotNull String... messages) {
        for (String m : messages) {
            capture(m);
        }
    }

    @Override
    public void sendMessage(@NotNull Component message) {
        String plain = PlainTextComponentSerializer.plainText().serialize(message);
        capture(plain);
    }

    @Override
    public void sendRichMessage(@NotNull String message) {
        capture(message);
    }

    @Override
    public void sendPlainMessage(@NotNull String message) {
        capture(message);
    }

    @Override
    public @NotNull Server getServer() { return delegate.getServer(); }

    @Override
    public @NotNull String getName() { return delegate.getName(); }

    @Override
    public @NotNull Component name() { return Component.text(getName()); }

    @Override
    public @NotNull CommandSender.Spigot spigot() { return spigotWrapper; }

    @Override
    public boolean isPermissionSet(@NotNull String name) { return delegate.isPermissionSet(name); }

    @Override
    public boolean isPermissionSet(@NotNull Permission perm) { return delegate.isPermissionSet(perm); }

    @Override
    public boolean hasPermission(@NotNull String name) { return delegate.hasPermission(name); }

    @Override
    public boolean hasPermission(@NotNull Permission perm) { return delegate.hasPermission(perm); }

    @Override
    public @NotNull PermissionAttachment addAttachment(@NotNull Plugin plugin, @NotNull String name, boolean value) {
        return delegate.addAttachment(plugin, name, value);
    }

    @Override
    public @NotNull PermissionAttachment addAttachment(@NotNull Plugin plugin) {
        return delegate.addAttachment(plugin);
    }

    @Override
    public @Nullable PermissionAttachment addAttachment(@NotNull Plugin plugin, @NotNull String name, boolean value, int ticks) {
        return delegate.addAttachment(plugin, name, value, ticks);
    }

    @Override
    public @Nullable PermissionAttachment addAttachment(@NotNull Plugin plugin, int ticks) {
        return delegate.addAttachment(plugin, ticks);
    }

    @Override
    public void removeAttachment(@NotNull PermissionAttachment attachment) {
        delegate.removeAttachment(attachment);
    }

    @Override
    public void recalculatePermissions() {
        delegate.recalculatePermissions();
    }

    @Override
    public @NotNull Set<PermissionAttachmentInfo> getEffectivePermissions() {
        return delegate.getEffectivePermissions();
    }

    @Override
    public boolean isOp() { return delegate.isOp(); }

    @Override
    public void setOp(boolean value) { delegate.setOp(value); }

    @Override
    public boolean isConversing() { return delegate.isConversing(); }

    @Override
    public void acceptConversationInput(@NotNull String input) { delegate.acceptConversationInput(input); }

    @Override
    public boolean beginConversation(@NotNull Conversation conversation) { return delegate.beginConversation(conversation); }

    @Override
    public void abandonConversation(@NotNull Conversation conversation) { delegate.abandonConversation(conversation); }

    @Override
    public void abandonConversation(@NotNull Conversation conversation, @NotNull ConversationAbandonedEvent details) {
        delegate.abandonConversation(conversation, details);
    }

    @Override
    public void sendRawMessage(@NotNull String message) { capture(message); }

    @Override
    public void sendRawMessage(@Nullable UUID sender, @NotNull String message) { capture(message); }
}
