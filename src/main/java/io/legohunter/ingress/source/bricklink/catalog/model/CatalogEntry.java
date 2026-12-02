package io.legohunter.ingress.source.bricklink.catalog.model;

import com.fasterxml.jackson.dataformat.xml.annotation.JacksonXmlProperty;
import lombok.Getter;
import lombok.Setter;
import lombok.ToString;
import lombok.extern.slf4j.Slf4j;

@Setter
@Getter
@ToString
@Slf4j
public class CatalogEntry {

    @JacksonXmlProperty(localName = "ITEMTYPE")
    private String itemType;

    @JacksonXmlProperty(localName = "ITEMID")
    private String itemId;

    @JacksonXmlProperty(localName = "ITEMNAME")
    private String itemName;

    @JacksonXmlProperty(localName = "CATEGORY")
    private Integer category;

    @JacksonXmlProperty(localName = "ITEMYEAR")
    private Integer itemYear;

    @JacksonXmlProperty(localName = "ITEMWEIGHT")
    private String itemWeight;

    @JacksonXmlProperty(localName = "ITEMDIMX")
    private Float itemDimX;

    @JacksonXmlProperty(localName = "ITEMDIMY")
    private Float itemDimY;

    @JacksonXmlProperty(localName = "ITEMDIMZ")
    private Float itemDimZ;

    /**
     * Start of the catalog load that carried this entry, in seconds since the epoch. Not part of BrickLink's
     * file: the load sets it, the same value on every entry of one file. Null on an entry published before
     * loads were stamped.
     */
    private Long catalogLoadEpochSecond;

    /**
     * Key of the catalog file this entry came from. With {@link #catalogLoadEpochSecond} it identifies the load.
     * Like the two fields below, the load sets it; null on an entry published before loads were tallied, which
     * is stored without being counted.
     */
    private String catalogLoadFileKey;

    /** Position of this entry in its file, from 0. An entry delivered twice is counted once. */
    private Integer catalogLoadPosition;

    /** How many entries the file has. The load is finished when that many positions are stored. */
    private Integer catalogLoadEntries;
}
