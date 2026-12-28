package io.github.xxd763795151.esl.internal;

import io.github.xxd763795151.esl.command.EslCommand;
import io.github.xxd763795151.esl.command.LogLevel;
import io.github.xxd763795151.esl.event.EventFormat;
import io.github.xxd763795151.esl.event.EventNames;
import io.github.xxd763795151.esl.protocol.HeaderNames;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Server-side state FreeSWITCH keeps per socket (subscriptions, filters, log level), mirrored from
 * successfully acknowledged commands. Used to subscribe on demand and to restore the state after a reconnect.
 */
public final class SessionState {

    private final Set<String> events = new LinkedHashSet<>();
    /** Events removed while {@code ALL} is subscribed: FreeSWITCH then receives everything but these. */
    private final Set<String> excluded = new LinkedHashSet<>();
    private final Set<String> customSubclasses = new LinkedHashSet<>();
    private final Set<Map.Entry<String, String>> filters = new LinkedHashSet<>();
    private EventFormat format;
    private LogLevel logLevel;
    private boolean myEvents;

    /** Records the effect of a command FreeSWITCH acknowledged with {@code +OK}. */
    public synchronized void record(EslCommand command) {
        if (command instanceof EslCommand.Event event) {
            format = event.format();
            addEventTokens(event.events(), true);
        } else if (command instanceof EslCommand.NixEvent nix) {
            addEventTokens(nix.events(), false);
        } else if (command instanceof EslCommand.NoEvents) {
            events.clear();
            excluded.clear();
            customSubclasses.clear();
        } else if (command instanceof EslCommand.Filter filter) {
            filters.add(Map.entry(filter.header(), filter.value()));
        } else if (command instanceof EslCommand.FilterDelete delete) {
            if (delete.value() == null && "all".equalsIgnoreCase(delete.header())) {
                filters.clear();
            } else if (delete.value() == null) {
                filters.removeIf(entry -> entry.getKey().equalsIgnoreCase(delete.header()));
            } else {
                filters.removeIf(entry -> entry.getKey().equalsIgnoreCase(delete.header())
                        && entry.getValue().equals(delete.value()));
            }
        } else if (command instanceof EslCommand.Log log) {
            logLevel = log.level();
        } else if (command instanceof EslCommand.NoLog) {
            logLevel = null;
        } else if (command instanceof EslCommand.MyEvents) {
            myEvents = true;
        }
    }

    /**
     * FreeSWITCH treats every token after {@code CUSTOM} as a subclass, which is why subclasses are tracked
     * separately and always replayed last. Removing an event while {@code ALL} is subscribed makes FreeSWITCH
     * expand {@code ALL} into every single event but that one ({@code nixevent CUSTOM} only switches to
     * subclasses), which is mirrored as an exclusion.
     */
    private void addEventTokens(List<String> tokens, boolean add) {
        boolean custom = false;
        for (String token : tokens) {
            if (custom) {
                if (add) {
                    customSubclasses.add(token);
                } else {
                    customSubclasses.remove(token);
                }
                continue;
            }
            String name = token.toUpperCase(Locale.ROOT);
            if (add) {
                events.add(name);
                if (EventNames.ALL.equals(name)) {
                    excluded.clear();
                } else {
                    excluded.remove(name);
                }
            } else if (EventNames.ALL.equals(name)) {
                events.clear();
                excluded.clear();
            } else {
                events.remove(name);
                if (events.contains(EventNames.ALL) && !EventNames.CUSTOM.equals(name)) {
                    excluded.add(name);
                }
            }
            custom = EventNames.CUSTOM.equals(name);
        }
    }

    public synchronized boolean isSubscribed(String eventName) {
        String name = eventName.toUpperCase(Locale.ROOT);
        return events.contains(name) || (events.contains(EventNames.ALL) && !excluded.contains(name));
    }

    public synchronized boolean myEventsEnabled() {
        return myEvents;
    }

    /** Whether the active server-side filters admit the events required by an operation. */
    public enum Delivery { ALLOWED, BLOCKED, UNKNOWN }

    public synchronized Delivery jobDelivery(String jobUuid) {
        return delivery(EventNames.BACKGROUND_JOB, null, jobUuid);
    }

    public synchronized Delivery executeDelivery(String uuid) {
        Delivery completed = delivery(EventNames.CHANNEL_EXECUTE_COMPLETE, uuid, null);
        if (completed != Delivery.ALLOWED) {
            return completed;
        }
        // A successful execution can still finish when only the early hangup notification is hidden.
        return delivery(EventNames.CHANNEL_HANGUP_COMPLETE, uuid, null) == Delivery.ALLOWED
                ? Delivery.ALLOWED : Delivery.UNKNOWN;
    }

    // mod_event_socket requires at least one positive match. A matching exclusion overrides it.
    // Leave regexes and headers only known to FreeSWITCH to the server, with a bounded wait.
    private Delivery delivery(String event, String uuid, String jobUuid) {
        if (filters.isEmpty()) {
            return Delivery.ALLOWED;
        }
        boolean matched = false;
        boolean possibleMatch = false;
        boolean possibleExclusion = false;
        for (Map.Entry<String, String> filter : filters) {
            String header = filter.getKey();
            String value = filter.getValue();
            boolean positive = true;
            int start = 0;
            while (start < value.length()) {
                char prefix = value.charAt(start);
                if (prefix == '+' || prefix == '-') {
                    positive = prefix == '+';
                } else if (prefix != ' ') {
                    break;
                }
                start++;
            }
            String actual;
            if (HeaderNames.EVENT_NAME.equalsIgnoreCase(header)) {
                actual = event;
            } else if (HeaderNames.UNIQUE_ID.equalsIgnoreCase(header)) {
                actual = uuid;
            } else if (HeaderNames.JOB_UUID.equalsIgnoreCase(header)) {
                actual = jobUuid;
            } else {
                possibleMatch |= positive;
                possibleExclusion |= !positive;
                continue;
            }
            if (actual == null) {
                continue;
            }
            if (value.startsWith("/")) {
                possibleMatch = true;
            } else if (actual.equalsIgnoreCase(value.substring(start))) {
                if (!positive) {
                    return Delivery.BLOCKED;
                }
                matched = true;
            }
        }
        if (matched && !possibleExclusion) {
            return Delivery.ALLOWED;
        }
        return matched || possibleMatch ? Delivery.UNKNOWN : Delivery.BLOCKED;
    }

    public synchronized void clear() {
        events.clear();
        excluded.clear();
        customSubclasses.clear();
        filters.clear();
        logLevel = null;
        myEvents = false;
    }

    /** Commands that rebuild this state on a fresh socket, in a safe order. */
    public synchronized List<EslCommand> replayCommands(EventFormat defaultFormat) {
        List<EslCommand> commands = new ArrayList<>();
        List<String> tokens = new ArrayList<>();
        events.stream().filter(name -> !EventNames.CUSTOM.equals(name)).forEach(tokens::add);
        if (events.contains(EventNames.CUSTOM) || !customSubclasses.isEmpty()) {
            tokens.add(EventNames.CUSTOM);
            tokens.addAll(customSubclasses);
        }
        if (!tokens.isEmpty()) {
            commands.add(new EslCommand.Event(format != null ? format : defaultFormat, tokens));
        }
        if (events.contains(EventNames.ALL) && !excluded.isEmpty()) {
            commands.add(new EslCommand.NixEvent(List.copyOf(excluded)));
        }
        filters.forEach(filter -> commands.add(new EslCommand.Filter(filter.getKey(), filter.getValue())));
        if (logLevel != null) {
            commands.add(new EslCommand.Log(logLevel));
        }
        return commands;
    }
}
