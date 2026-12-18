package fitcamx.app;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import java.util.regex.Pattern;
import javax.xml.parsers.ParserConfigurationException;
import javax.xml.parsers.SAXParserFactory;
import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;
import org.xml.sax.XMLReader;
import org.xml.sax.ext.DefaultHandler2;

/** A single Depth: 1 multistatus. Only a successful DAV:resourcetype can grant a row. */
final class DavListing extends DefaultHandler2 {
    private static final Pattern SUCCESS = Pattern.compile("HTTP/1\\.[01] 2[0-9]{2}( .*)?");
    private static final String INVALID = "Invalid or oversized WebDAV folder list.";
    private final String authority, root;
    private final TreeSet<String> names = new TreeSet<>();
    private boolean self;

    private enum Node { DOCUMENT, MULTISTATUS, RESPONSE, HREF, STATUS, PROPSTAT, PROP, TYPE, COLLECTION, OTHER }
    private final Node[] stack = new Node[32];
    private final StringBuilder text = new StringBuilder();
    private int depth;
    private String href;
    private boolean allowed, folder, collection;
    private Boolean propSuccess;

    DavListing(String authority, String root) {
        this.authority = authority;
        this.root = root;
        stack[0] = Node.DOCUMENT;
    }

    List<String> folders() {
        return new ArrayList<>(names);
    }

    void parse(InputStream body) throws IOException {
        try {
            SAXParserFactory factory = SAXParserFactory.newInstance();
            factory.setNamespaceAware(true);
            XMLReader reader = factory.newSAXParser().getXMLReader();
            reader.setContentHandler(this);
            reader.setErrorHandler(this);
            reader.setEntityResolver(this);
            // KitKat's Expat supports the SAX lexical handler, not Xerces' disallow-doctype feature.
            reader.setProperty("http://xml.org/sax/properties/lexical-handler", this);
            reader.parse(new InputSource(body));
        } catch (ParserConfigurationException | SAXException e) {
            throw new NasClient.TransferError(INVALID);
        }
        if (!self && names.isEmpty()) throw new NasClient.TransferError(INVALID);
    }

    @Override public void startDTD(String name, String publicId, String systemId) throws SAXException {
        throw new SAXException();
    }

    @Override public InputSource resolveEntity(String publicId, String systemId) throws SAXException {
        throw new SAXException();
    }

    @Override public InputSource resolveEntity(String name, String publicId, String base, String systemId)
            throws SAXException {
        throw new SAXException();
    }

    private static Node child(Node parent, String name) {
        switch (parent) {
            case DOCUMENT: if (name.equals("multistatus")) return Node.MULTISTATUS; break;
            case MULTISTATUS: if (name.equals("response")) return Node.RESPONSE; break;
            case RESPONSE:
                if (name.equals("href")) return Node.HREF;
                if (name.equals("propstat")) return Node.PROPSTAT;
                if (name.equals("status")) return Node.STATUS;
                break;
            case PROPSTAT:
                if (name.equals("prop")) return Node.PROP;
                if (name.equals("status")) return Node.STATUS;
                break;
            case PROP: if (name.equals("resourcetype")) return Node.TYPE; break;
            case TYPE: if (name.equals("collection")) return Node.COLLECTION; break;
            default: break;
        }
        return Node.OTHER;
    }

    @Override public void startElement(String ns, String name, String qName, Attributes attributes) throws SAXException {
        Node parent = stack[depth];
        if (parent == Node.HREF || parent == Node.STATUS || depth + 1 == stack.length) throw new SAXException();
        Node node = "DAV:".equals(ns) ? child(parent, name) : Node.OTHER;
        if (parent == Node.DOCUMENT && node != Node.MULTISTATUS) throw new SAXException();
        stack[++depth] = node;
        switch (node) {
            case RESPONSE:
                href = null;
                allowed = true;
                folder = false;
                break;
            case PROPSTAT:
                propSuccess = null;
                collection = false;
                break;
            case HREF: case STATUS: text.setLength(0); break;
            case COLLECTION: collection = true; break;
            default: break;
        }
    }

    @Override public void characters(char[] chars, int start, int length) throws SAXException {
        if (stack[depth] == Node.HREF || stack[depth] == Node.STATUS) {
            if (text.length() + length > 8192) throw new SAXException();
            text.append(chars, start, length);
        }
    }

    @Override public void endElement(String ns, String name, String qName) throws SAXException {
        switch (stack[depth--]) {
            case HREF:
                if (href != null) throw new SAXException();
                href = text.toString();
                break;
            case STATUS:
                boolean success = SUCCESS.matcher(text.toString().trim()).matches();
                if (stack[depth] == Node.RESPONSE) allowed &= success;
                else {
                    if (propSuccess != null) throw new SAXException();
                    propSuccess = success;
                }
                break;
            case PROPSTAT:
                if (collection && Boolean.TRUE.equals(propSuccess)) folder = true;
                break;
            case RESPONSE:
                if (href != null) add(href, allowed && folder);
                break;
            default: break;
        }
    }

    private void add(String value, boolean isFolder) throws SAXException {
        URI uri;
        String path;
        try {
            uri = new URI(value);
            if (uri.isAbsolute()) {
                if (!"https".equalsIgnoreCase(uri.getScheme()) || !authority.equalsIgnoreCase(uri.getRawAuthority())) return;
            } else if (!value.startsWith("/") || value.startsWith("//")) return;
            path = NasClient.collectionPath(uri);
        } catch (URISyntaxException | IOException e) {
            return; // Unusable href; never resolve or follow it.
        }
        if (path.equals(root)) {
            if (!isFolder) throw new SAXException();
            self = true;
        } else if (isFolder && path.startsWith(root) && path.indexOf('/', root.length()) == path.length() - 1) {
            String decoded = uri.getPath();
            int end = decoded.endsWith("/") ? decoded.length() - 1 : decoded.length();
            names.add(decoded.substring(decoded.lastIndexOf('/', end - 1) + 1, end));
            if (names.size() > 1024) throw new SAXException();
        }
    }
}
