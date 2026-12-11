package org.soxhlet.pipeline.service;

import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.net.URI;

/**
 * Fetches a generated image from where the pipeline recorded it. Images are always reached over
 * HTTP (ComfyUI's /view endpoint), never from a path on disk, so ComfyUI may run on another machine.
 */
@Service
public class ImageSource {

    public record Image(byte[] bytes, MediaType contentType) {}

    private final RestClient http = RestClient.builder().build();

    public Image fetch(String location) {
        if (location == null || !(location.startsWith("http://") || location.startsWith("https://"))) {
            throw new IllegalArgumentException("unsupported image location '" + location
                    + "': images are fetched over HTTP");
        }
        ResponseEntity<byte[]> resp = http.get().uri(URI.create(location)).retrieve().toEntity(byte[].class);
        byte[] bytes = resp.getBody();
        if (bytes == null || bytes.length == 0) throw new IllegalStateException("empty image at " + location);
        MediaType type = resp.getHeaders().getContentType();
        return new Image(bytes, type != null ? type : MediaType.IMAGE_PNG);
    }
}
