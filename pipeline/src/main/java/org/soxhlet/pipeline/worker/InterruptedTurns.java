package org.soxhlet.pipeline.worker;

import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.logging.Logger;

/**
 * A restart kills any agent turn in progress, and the chat would then look as if work were still going on.
 * At startup, every conversation whose last message shows an unfinished turn gets a plain message saying so.
 * An unfinished turn is one whose last message is a progress note or a scoring result, or a user message
 * that was never answered. After the notice the conversation ends in an ordinary agent message, so a later
 * restart does not repeat it.
 */
@Component
public class InterruptedTurns {

    private static final Logger log = Logger.getLogger(InterruptedTurns.class.getName());

    static final String NOTICE = "The pipeline was restarted while I was working on this, so I stopped part-way. "
            + "Send me a message and I will carry on from where the images stand. If you had just sent me a "
            + "message, please send it again.";

    private final NamedParameterJdbcTemplate jdbc;

    public InterruptedTurns(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        try {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT conversation_id FROM (" +
                    "  SELECT DISTINCT ON (conversation_id) conversation_id, role, kind " +
                    "  FROM chat_messages ORDER BY conversation_id, created_at DESC" +
                    ") last WHERE kind IN ('note', 'scoring') OR (role = 'user' AND kind IS NULL)",
                    Map.of());
            for (Map<String, Object> r : rows) {
                jdbc.update("INSERT INTO chat_messages (conversation_id, role, content) " +
                            "VALUES (:c, 'assistant', :m)", Map.of("c", r.get("conversation_id"), "m", NOTICE));
                log.info("Told conversation " + r.get("conversation_id") + " that its turn was interrupted by a restart");
            }
        } catch (Exception e) {
            log.severe("Could not check for interrupted turns: " + e);
        }
    }
}
