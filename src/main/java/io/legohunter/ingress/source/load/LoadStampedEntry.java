package io.legohunter.ingress.source.load;

import lombok.Getter;
import lombok.Setter;

import java.util.List;

/**
 * What an entry of a catalog file carries about the load it belongs to, so that {@link CatalogFileLoadTracker}
 * can tell when every entry of the file is stored. The entries of one file are stored by several consumers in
 * no fixed order, so no message can mark the end; position and total can.
 *
 * <p>The file listener sets the four fields. They are null on an entry published before loads were tallied;
 * such an entry is stored without being counted.
 */
@Getter
@Setter
public abstract class LoadStampedEntry {
    /** Start of the load, in seconds since the epoch: the same on every entry of one file. */
    private Long catalogLoadEpochSecond;
    /** Key of the file the entry came from. With the load time it identifies the load. */
    private String catalogLoadFileKey;
    /** Position of the entry in its file, from 0. An entry delivered twice is counted once. */
    private Integer catalogLoadPosition;
    /** How many entries the file has. The load is finished when that many positions are stored. */
    private Integer catalogLoadEntries;

    /** Stamps every entry of one file with the same load. */
    public static void stampAll(List<? extends LoadStampedEntry> entries, String fileKey, long loadEpochSecond) {
        for (int position = 0; position < entries.size(); position++) {
            LoadStampedEntry entry = entries.get(position);
            entry.setCatalogLoadEpochSecond(loadEpochSecond);
            entry.setCatalogLoadFileKey(fileKey);
            entry.setCatalogLoadPosition(position);
            entry.setCatalogLoadEntries(entries.size());
        }
    }

    /** Whether the entry says which load it belongs to. */
    public boolean loadStamped() {
        return catalogLoadEpochSecond != null && catalogLoadFileKey != null && catalogLoadPosition != null
                && catalogLoadEntries != null;
    }
}
