package org.soxhlet.pipeline.api;

import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.soxhlet.pipeline.service.ImageSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.logging.Logger;

@RestController
public class ImageController {

    private static final Logger log = Logger.getLogger(ImageController.class.getName());

    private final NamedParameterJdbcTemplate jdbc;
    private final ImageSource images;

    public ImageController(NamedParameterJdbcTemplate jdbc, ImageSource images) {
        this.jdbc = jdbc;
        this.images = images;
    }

    /** The cheap checks recorded for an image (see SettingCheck), with what each was checked against. */
    @GetMapping("/image/{imageUuid}/checks")
    public List<Map<String, Object>> checks(@PathVariable String imageUuid) {
        return jdbc.queryForList(
                "SELECT check_name, phrase, target_sim, rival_sim, rival_phrase, margin, truncated, error, created_at::text " +
                "FROM image_checks WHERE image_uuid = :id ORDER BY check_name",
                Map.of("id", java.util.UUID.fromString(imageUuid)));
    }

    @GetMapping("/image/{imageUuid}")
    public ResponseEntity<byte[]> getImage(@PathVariable String imageUuid) {
        List<String> paths = jdbc.queryForList(
                "SELECT image_path FROM images WHERE image_uuid = :id AND image_path IS NOT NULL",
                Map.of("id", java.util.UUID.fromString(imageUuid)), String.class);

        if (paths.isEmpty()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .body("image not found or not yet generated".getBytes());
        }
        try {
            ImageSource.Image image = images.fetch(paths.get(0));
            return ResponseEntity.ok().contentType(image.contentType()).body(image.bytes());
        } catch (Exception e) {
            log.warning("Failed to serve image " + imageUuid + ": " + e.getMessage());
            return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                    .body(("error: " + e.getMessage()).getBytes());
        }
    }
}
