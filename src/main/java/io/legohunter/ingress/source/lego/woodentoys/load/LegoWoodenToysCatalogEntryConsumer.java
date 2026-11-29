package io.legohunter.ingress.source.lego.woodentoys.load;

import lombok.RequiredArgsConstructor;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.messaging.handler.annotation.Payload;
import org.springframework.stereotype.Component;

/** Receives the messages of a wooden toys catalog load, in order, and hands each to the load. */
@Component
@RequiredArgsConstructor
public class LegoWoodenToysCatalogEntryConsumer {
    private final LegoWoodenToysCatalogLoadService loadService;

    @KafkaListener(
            topics = "${kafka.topic-configuration.lego-wooden-toys-catalog-entry.topic}",
            groupId = "${kafka.topic-configuration.lego-wooden-toys-catalog-entry.consumer.group-id}",
            containerFactory = "legoWoodenToysCatalogEntryContainerFactory")
    public void listen(@Payload WoodenToysCatalogEntryMessage message) {
        loadService.accept(message);
    }
}
