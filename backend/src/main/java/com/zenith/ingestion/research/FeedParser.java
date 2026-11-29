package com.zenith.ingestion.research;

import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import java.io.ByteArrayInputStream;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * RSS 2.0 and Atom 1.0 parsing with the JDK's StAX reader (no dependency). DTDs and external entities are disabled,
 * so a hostile feed cannot read local files or expand entities. Text fields are returned raw (often HTML); turning them
 * into plain text is the caller's job.
 */
public final class FeedParser {

    public enum Format { RSS, ATOM }

    public record Item(String guid, String link, String title, String html, String author, List<String> categories,
                       Instant publishedAt, String rawDate) {}

    public record Feed(Format format, String language, List<Item> items) {}

    private static final String ATOM = "http://www.w3.org/2005/Atom";
    private static final String CONTENT = "http://purl.org/rss/1.0/modules/content/";
    private static final String DC = "http://purl.org/dc/elements/1.1/";
    private static final DateTimeFormatter RFC822_NAMED_ZONE = DateTimeFormatter.ofPattern("EEE, d MMM yyyy HH:mm[:ss] zzz", Locale.ENGLISH);
    private static final DateTimeFormatter RFC822_NO_WEEKDAY = DateTimeFormatter.ofPattern("d MMM yyyy HH:mm[:ss] Z", Locale.ENGLISH);

    private FeedParser() {}

    public static Feed parse(byte[] xml) {
        XMLInputFactory f = XMLInputFactory.newFactory();
        f.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        f.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        f.setProperty(XMLInputFactory.IS_NAMESPACE_AWARE, true);
        try {
            XMLStreamReader r = f.createXMLStreamReader(new ByteArrayInputStream(xml));
            try {
                while (r.hasNext() && r.next() != XMLStreamConstants.START_ELEMENT) { /* skip prolog */ }
                String root = r.getLocalName();
                if ("rss".equals(root) || "RDF".equals(root)) return rss(r);
                if ("feed".equals(root) && ATOM.equals(r.getNamespaceURI())) return atom(r);
                throw new IllegalArgumentException("Not an RSS or Atom feed (root <" + root + ">)");
            } finally {
                r.close();
            }
        } catch (XMLStreamException e) {
            throw new IllegalArgumentException("Malformed feed XML: " + e.getMessage(), e);
        }
    }

    private static Feed rss(XMLStreamReader r) throws XMLStreamException {
        List<Item> items = new ArrayList<>();
        String language = null;
        while (r.hasNext()) {
            if (r.next() != XMLStreamConstants.START_ELEMENT) continue;
            String name = r.getLocalName();
            if ("language".equals(name) && blank(r.getNamespaceURI())) {
                language = text(r);
            } else if ("item".equals(name)) {
                items.add(rssItem(r));
            }
        }
        return new Feed(Format.RSS, language, items);
    }

    private static Item rssItem(XMLStreamReader r) throws XMLStreamException {
        String guid = null, link = null, title = null, description = null, encoded = null, author = null, date = null;
        List<String> categories = new ArrayList<>();
        int depth = 1;
        while (depth > 0) {
            int e = r.next();
            if (e == XMLStreamConstants.END_ELEMENT) { depth--; continue; }
            if (e != XMLStreamConstants.START_ELEMENT) continue;
            String ns = r.getNamespaceURI() == null ? "" : r.getNamespaceURI();
            switch (r.getLocalName()) {
                case "guid" -> guid = text(r);
                case "link" -> { if (ns.isEmpty()) link = text(r); else skip(r); }
                case "title" -> { if (ns.isEmpty()) title = text(r); else skip(r); }
                case "description" -> { if (ns.isEmpty()) description = text(r); else skip(r); }
                case "encoded" -> { if (CONTENT.equals(ns)) encoded = text(r); else skip(r); }
                case "creator" -> { if (DC.equals(ns) && author == null) author = text(r); else skip(r); }
                case "author" -> { if (author == null) author = text(r); else skip(r); }
                case "category" -> categories.add(text(r));
                case "pubDate" -> date = text(r);
                case "date" -> { if (DC.equals(ns) && date == null) date = text(r); else skip(r); }
                default -> skip(r);
            }
        }
        String html = blank(encoded) ? description : encoded;
        return new Item(trim(guid), trim(link), trim(title), html, trim(author), clean(categories), date(date), trim(date));
    }

    private static Feed atom(XMLStreamReader r) throws XMLStreamException {
        String language = r.getAttributeValue("http://www.w3.org/XML/1998/namespace", "lang");
        List<Item> items = new ArrayList<>();
        while (r.hasNext()) {
            if (r.next() == XMLStreamConstants.START_ELEMENT && "entry".equals(r.getLocalName())) items.add(atomEntry(r));
        }
        return new Feed(Format.ATOM, language, items);
    }

    private static Item atomEntry(XMLStreamReader r) throws XMLStreamException {
        String id = null, link = null, title = null, summary = null, content = null, author = null, published = null, updated = null;
        List<String> categories = new ArrayList<>();
        int depth = 1;
        while (depth > 0) {
            int e = r.next();
            if (e == XMLStreamConstants.END_ELEMENT) { depth--; continue; }
            if (e != XMLStreamConstants.START_ELEMENT) continue;
            switch (r.getLocalName()) {
                case "id" -> id = text(r);
                case "link" -> {
                    String rel = r.getAttributeValue(null, "rel");
                    if ((rel == null || "alternate".equals(rel)) && link == null) link = r.getAttributeValue(null, "href");
                    skip(r);
                }
                case "title" -> title = text(r);
                case "summary" -> summary = text(r);
                case "content" -> content = text(r);
                case "author" -> { String a = authorName(r); if (author == null) author = a; }
                case "category" -> { String t = r.getAttributeValue(null, "term"); if (t != null) categories.add(t); skip(r); }
                case "published" -> published = text(r);
                case "updated" -> updated = text(r);
                default -> skip(r);
            }
        }
        String date = published != null ? published : updated;
        return new Item(trim(id), trim(link), trim(title), blank(content) ? summary : content, trim(author), clean(categories),
            date(date), trim(date));
    }

    private static String authorName(XMLStreamReader r) throws XMLStreamException {
        String name = null;
        int depth = 1;
        while (depth > 0) {
            int e = r.next();
            if (e == XMLStreamConstants.END_ELEMENT) depth--;
            else if (e == XMLStreamConstants.START_ELEMENT) {
                if ("name".equals(r.getLocalName())) name = text(r); else skip(r);
            }
        }
        return name;
    }

    /** All character data inside the current element, nested markup (Atom xhtml content) flattened to its text. */
    private static String text(XMLStreamReader r) throws XMLStreamException {
        StringBuilder sb = new StringBuilder();
        int depth = 1;
        while (depth > 0) {
            int e = r.next();
            switch (e) {
                case XMLStreamConstants.START_ELEMENT -> depth++;
                case XMLStreamConstants.END_ELEMENT -> depth--;
                case XMLStreamConstants.CHARACTERS, XMLStreamConstants.CDATA, XMLStreamConstants.SPACE -> sb.append(r.getText());
                default -> { }
            }
        }
        return sb.toString();
    }

    private static void skip(XMLStreamReader r) throws XMLStreamException {
        text(r);
    }

    /** RFC 822/1123 (RSS) or ISO-8601 (Atom). Unparseable dates return null and the caller labels the time RETRIEVED. */
    static Instant date(String s) {
        if (blank(s)) return null;
        String v = s.trim();
        // The weekday is redundant and feeds sometimes get it wrong; a wrong weekday must not discard a valid date.
        String noWeekday = v.replaceFirst("^[A-Za-z]{3,9},\\s*", "");
        for (DateTimeFormatter fmt : List.of(DateTimeFormatter.RFC_1123_DATE_TIME, RFC822_NAMED_ZONE, RFC822_NO_WEEKDAY)) {
            for (String candidate : List.of(v, noWeekday)) {
                try {
                    return ZonedDateTime.parse(candidate, fmt).toInstant();
                } catch (DateTimeParseException ignored) { }
            }
        }
        try {
            return OffsetDateTime.parse(v).toInstant();
        } catch (DateTimeParseException ignored) { }
        try {
            return Instant.parse(v);
        } catch (DateTimeParseException ignored) {
            return null;
        }
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    private static String trim(String s) {
        return blank(s) ? null : s.trim();
    }

    private static List<String> clean(List<String> categories) {
        return categories.stream().map(String::trim).filter(c -> !c.isEmpty()).distinct().toList();
    }
}
