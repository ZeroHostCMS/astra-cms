package io.astra.apps.express;

import io.astra.spi.doc.Document;
import io.astra.spi.release.Releases;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Background job work is split by pod, so a canary pod gets its share of job calls; stale work is taken by anyone. */
class JobBatchesTest {

    private static Releases on(String pod, List<String> pods) {
        return new Releases() {
            @Override public String pod() { return pod; }
            @Override public List<String> livePods() { return pods; }
            @Override public <T> Optional<Bound<T>> plugin(String slot, String customer, Class<T> spi) { return Optional.empty(); }
            @Override public Optional<Artifact> artifact(String slot, String customer) { return Optional.empty(); }
            @Override public void record(Artifact artifact, boolean ok, long nanos) { }
        };
    }

    private static List<Document> waybills(int n, Instant modified) {
        List<Document> out = new ArrayList<>();
        for (int i = 0; i < n; i++) out.add(new Document("Waybill", new HashMap<>()).name("WB-" + i).modifiedAt(modified));
        return out;
    }

    @Test
    void twoPodsSplitTheQueueWithoutOverlap() {
        List<String> pods = List.of("pod-a", "pod-b");
        List<Document> queue = waybills(400, Instant.now());
        List<Document> a = JobBatches.share(queue, on("pod-a", pods));
        List<Document> b = JobBatches.share(queue, on("pod-b", pods));
        assertEquals(400, a.size() + b.size());
        Set<String> overlap = new HashSet<>(a.stream().map(Document::name).toList());
        overlap.retainAll(b.stream().map(Document::name).toList());
        assertEquals(Set.of(), overlap);
        assertTrue(a.size() > 150 && b.size() > 150, "each pod gets a fair share: " + a.size() + " / " + b.size());
    }

    @Test
    void workLeftByItsPodIsTakenByAnyPod() {
        List<Document> stale = waybills(50, Instant.now().minus(JobBatches.STEAL_AFTER).minusSeconds(1));
        assertEquals(50, JobBatches.share(stale, on("pod-a", List.of("pod-a", "pod-b"))).size());
    }

    @Test
    void aSinglePodTakesEverything() {
        List<Document> queue = waybills(30, Instant.now());
        assertEquals(30, JobBatches.share(queue, on("pod-a", List.of("pod-a"))).size());
    }
}
