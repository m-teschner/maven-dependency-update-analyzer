package de.mdua.maven;

import de.mdua.domain.ArtifactKey;
import java.io.IOException;
import java.io.StringReader;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;
import javax.xml.XMLConstants;
import javax.xml.parsers.ParserConfigurationException;
import javax.xml.parsers.SAXParserFactory;
import org.xml.sax.Attributes;
import org.xml.sax.InputSource;
import org.xml.sax.Locator;
import org.xml.sax.SAXException;
import org.xml.sax.helpers.DefaultHandler;

/** Source ranges from a secure XML parser let the planner keep all unrelated POM text verbatim. */
final class PomVersionDocument extends DefaultHandler {
    private static final String POM_NAMESPACE = "http://maven.apache.org/POM/4.0.0";
    private static final Pattern VERSION_PROPERTY = Pattern.compile("\\$\\{([\\p{L}_][\\p{L}\\p{N}_.-]*)}");
    private final Path path;
    private final String xml;
    private final int[] lines;
    private final ArrayDeque<Element> open = new ArrayDeque<>();
    private Locator locator;
    private Element project;
    private Element owner;

    PomVersionDocument(Path path, String xml) throws IOException {
        this.path = path;
        this.xml = xml;
        var starts = new ArrayList<Integer>();
        starts.add(xml.startsWith("\uFEFF") ? 1 : 0);
        for (int i = 0; i < xml.length(); i++) {
            if (xml.charAt(i) == '\r' && i + 1 < xml.length() && xml.charAt(i + 1) == '\n') {
                i++;
            }
            if (xml.charAt(i) == '\n' || xml.charAt(i) == '\r') {
                starts.add(i + 1);
            }
        }
        lines = starts.stream().mapToInt(Integer::intValue).toArray();
        try {
            var factory = SAXParserFactory.newInstance();
            factory.setNamespaceAware(true);
            factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            var parser = factory.newSAXParser();
            parser.setProperty(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            parser.setProperty(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            parser.parse(new InputSource(new StringReader(xml.substring(lines[0]))), this);
            owner = project;
        } catch (ParserConfigurationException | SAXException exception) {
            throw new IOException("Die POM kann nicht sicher bearbeitet werden: " + path);
        }
    }

    @Override
    public void setDocumentLocator(Locator locator) {
        this.locator = locator;
    }

    @Override
    public void startElement(String uri, String name, String qualifiedName, Attributes attributes) throws SAXException {
        int content = position();
        int start = xml.lastIndexOf('<', content - 1);
        if (start < 0 || xml.charAt(content - 1) != '>') {
            throw new SAXException("XML source offset is unavailable");
        }
        var element = new Element(uri, name, qualifiedName, start, content);
        if (open.isEmpty()) {
            if (!name.equals("project") || !(uri.isEmpty() || uri.equals(POM_NAMESPACE))) {
                throw new SAXException("Unsupported POM format");
            }
            project = element;
        } else {
            var parent = open.peek();
            element.dependencyList = name.equals("dependencies") && uri.equals(parent.uri)
                    && (parent.name.equals("project") || parent.name.equals("profile")
                            || parent.name.equals("dependencyManagement"));
            parent.children.add(element);
        }
        open.push(element);
    }

    @Override
    public void characters(char[] chars, int start, int length) {
        if (!open.isEmpty()) {
            open.peek().text.append(chars, start, length);
        }
    }

    @Override
    public void endElement(String uri, String name, String qualifiedName) {
        Element element = open.pop();
        element.end = position();
        element.close = element.content == element.end ? element.content - 2
                : xml.lastIndexOf('<', element.end - 1);
    }

    private int position() {
        return lines[locator.getLineNumber() - 1] + locator.getColumnNumber() - 1;
    }

    Optional<Element> declaration(ArtifactKey library, boolean managed) throws IOException {
        var container = managed ? owner.child("dependencyManagement") : Optional.of(owner);
        var dependencies = container.flatMap(element -> element.child("dependencies"));
        var matches = dependencies.stream().flatMap(list -> list.children("dependency").stream())
                .filter(dependency -> matches(dependency, library)).toList();
        if (matches.size() > 1) {
            throw ambiguous();
        }
        return matches.stream().findFirst();
    }

    List<String> profileDeclarations(ArtifactKey library) {
        return profiles().stream().filter(profile -> hasProfileDependency(profile, library)
                || profile.child("dependencyManagement").filter(container -> hasProfileDependency(container, library))
                        .isPresent()).map(profile -> profile.value("id")).toList();
    }

    List<String> relatedProfiles(ArtifactKey library, boolean propertyVersion) {
        return profiles().stream().filter(profile -> hasProfileDependency(profile, library)
                || profile.child("dependencyManagement").filter(container -> hasProfileDependency(container, library)
                        || importsBom(container)).isPresent()
                || profile.child("modules").isPresent()
                || (propertyVersion && profile.child("properties").isPresent()))
                .map(profile -> profile.value("id")).toList();
    }

    private static boolean importsBom(Element owner) {
        return owner.child("dependencies").stream().flatMap(list -> list.children("dependency").stream())
                .anyMatch(dependency -> dependency.value("scope").equals("import"));
    }

    private List<Element> profiles() {
        return project.child("profiles").map(element -> element.children("profile")).orElseGet(List::of);
    }

    PomVersionDocument inProfile(String profileId) throws IOException {
        if (profileId == null) {
            owner = project;
        } else {
            var matches = profiles().stream().filter(profile -> profile.value("id").equals(profileId)).toList();
            if (matches.size() != 1) {
                throw ambiguous();
            }
            owner = matches.getFirst();
        }
        return this;
    }

    private static boolean hasProfileDependency(Element owner, ArtifactKey library) {
        return owner.child("dependencies").stream().flatMap(list -> list.children("dependency").stream())
                .anyMatch(dependency -> matches(dependency, library)
                        || dependency.value("groupId").contains("${") || dependency.value("artifactId").contains("${"));
    }

    Optional<String> profileAt(int line) {
        if (line < 1 || line > lines.length) {
            return Optional.empty();
        }
        int start = lines[line - 1];
        int next = line < lines.length ? lines[line] : xml.length();
        var matching = profiles().stream().filter(profile -> start < profile.end && next > profile.start).toList();
        return matching.size() == 1 ? Optional.of(matching.getFirst().value("id")) : Optional.empty();
    }

    private static boolean matches(Element dependency, ArtifactKey library) {
        return new ArtifactKey(dependency.value("groupId"), dependency.value("artifactId"), dependency.value("type"),
                Optional.of(dependency.value("classifier"))).equals(library);
    }

    String setVersion(ArtifactKey library, boolean managed, String target) throws IOException {
        return setVersion(library, managed, target, false);
    }

    String withAlternativeVersion(ArtifactKey library, String target) throws IOException {
        return setVersion(library, false, target, true);
    }

    private String setVersion(ArtifactKey library, boolean managed, String target, boolean replaceExpression)
            throws IOException {
        var existing = declaration(library, managed);
        if (existing.isPresent()) {
            var dependency = existing.orElseThrow();
            var version = dependency.child("version");
            if (version.isEmpty()) {
                return append(dependency, tag(dependency, "version", target));
            }
            var element = version.orElseThrow();
            if (element.text.toString().strip().equals(target)) {
                return xml;
            }
            if (!replaceExpression && element.text.toString().contains("${")) {
                throw new IOException("Der Versionsausdruck muss über sein Property geändert werden: " + path);
            }
            return setValue(element, target);
        }
        var container = managed ? owner.child("dependencyManagement") : Optional.of(owner);
        var list = container.flatMap(element -> element.child("dependencies"));
        Element prefix = list.or(() -> container).orElse(owner);
        String identity = tag(prefix, "groupId", library.groupId()) + tag(prefix, "artifactId", library.artifactId())
                + tag(prefix, "version", target);
        if (!library.type().equals("jar")) {
            identity += tag(prefix, "type", library.type());
        }
        if (library.classifier().isPresent()) {
            identity += tag(prefix, "classifier", library.classifier().orElseThrow());
        }
        String dependency = wrap(prefix, "dependency", identity);
        if (list.isPresent()) {
            return append(list.orElseThrow(), dependency);
        }
        String dependencies = wrap(prefix, "dependencies", dependency);
        return container.isPresent() ? append(container.orElseThrow(), dependencies)
                : append(owner, wrap(owner, "dependencyManagement", dependencies));
    }

    Optional<String> versionExpression(ArtifactKey library, boolean managed) throws IOException {
        return declaration(library, managed).map(dependency -> dependency.value("version"))
                .filter(value -> !value.isEmpty());
    }

    String text() {
        return xml;
    }

    Optional<String> versionProperty(ArtifactKey library, boolean managed) throws IOException {
        return propertyName(versionExpression(library, managed).orElse(""));
    }

    Optional<String> propertyName(String expression) throws IOException {
        if (!expression.contains("${")) {
            return Optional.empty();
        }
        var matcher = VERSION_PROPERTY.matcher(expression);
        if (!matcher.matches()) {
            throw new IOException("Der Versionsausdruck lässt sich keinem einzelnen Property zuordnen: " + path);
        }
        return Optional.of(matcher.group(1));
    }

    Optional<String> propertyValue(String name) throws IOException {
        return propertyElement(name).map(element -> element.text.toString().strip());
    }

    private Optional<Element> propertyElement(String name) throws IOException {
        var definitions = owner.child("properties").map(properties -> properties.children(name)).orElseGet(List::of);
        if (definitions.size() > 1) {
            throw new IOException("Das Property " + name + " ist mehrfach definiert: " + path);
        }
        return definitions.stream().findFirst();
    }

    String setProperty(ArtifactKey library, String name, String target) throws IOException {
        var element = propertyElement(name);
        if (element.map(value -> value.text.toString().strip().equals(target)).orElse(false)) {
            return xml;
        }
        if (usesOutsideLibrary(project, null, null, library, "${" + name + "}")) {
            throw new IOException("Das Property " + name + " wird auch außerhalb dieser Bibliotheksversion verwendet: "
                    + path);
        }
        if (element.isPresent()) {
            return setValue(element.orElseThrow(), target);
        }
        var properties = owner.child("properties");
        return properties.isPresent() ? append(properties.orElseThrow(), tag(properties.orElseThrow(), name, target))
                : append(owner, wrap(owner, "properties", tag(owner, name, target)));
    }

    private static boolean usesOutsideLibrary(Element element, Element parent, Element container,
            ArtifactKey library, String expression) {
        if (element.text.indexOf(expression) >= 0
                && !(element.name.equals("version") && parent != null && parent.name.equals("dependency")
                        && container != null && container.dependencyList && matches(parent, library))) {
            return true;
        }
        return element.children.stream().anyMatch(child -> usesOutsideLibrary(child, element, parent, library, expression));
    }

    private String setValue(Element element, String value) throws IOException {
        if (element.content == element.end || xml.substring(element.content, element.close).contains("<")) {
            throw ambiguous();
        }
        int start = element.content;
        int end = element.close;
        while (start < end && Character.isWhitespace(xml.charAt(start))) {
            start++;
        }
        while (start < end && Character.isWhitespace(xml.charAt(end - 1))) {
            end--;
        }
        return replace(start, end, escape(value));
    }

    String removeDirectVersion(ArtifactKey library) throws IOException {
        return removeVersion(library, false);
    }

    String removeVersion(ArtifactKey library, boolean managed) throws IOException {
        var version = declaration(library, managed).flatMap(dependency -> dependency.child("version"));
        if (version.isEmpty()) {
            return xml;
        }
        var element = version.orElseThrow();
        if (element.close < element.content || xml.substring(element.content, element.close).contains("<")) {
            throw ambiguous();
        }
        return remove(element);
    }

    String removeManagedVersion(ArtifactKey library) throws IOException {
        return removeBareDeclaration(library, true);
    }

    String removeDirectOverride(ArtifactKey library) throws IOException {
        return removeBareDeclaration(library, false);
    }

    private String removeBareDeclaration(ArtifactKey library, boolean managed) throws IOException {
        var declaration = declaration(library, managed);
        if (declaration.isEmpty()) {
            return xml;
        }
        var entry = declaration.orElseThrow();
        if (entry.children.stream().anyMatch(child ->
                !List.of("groupId", "artifactId", "type", "classifier", "version").contains(child.name))
                || xml.substring(entry.start, entry.end).contains("<!--")) {
            return xml;
        }
        return remove(entry);
    }

    private String remove(Element element) {
        int start = element.start;
        while (start > 0 && (xml.charAt(start - 1) == ' ' || xml.charAt(start - 1) == '\t')) {
            start--;
        }
        int end = element.end;
        while (end < xml.length() && (xml.charAt(end) == ' ' || xml.charAt(end) == '\t')) {
            end++;
        }
        if (start > 0 && (xml.charAt(start - 1) == '\n' || xml.charAt(start - 1) == '\r')
                && end < xml.length() && (xml.charAt(end) == '\r' || xml.charAt(end) == '\n')) {
            if (xml.charAt(end) == '\r' && end + 1 < xml.length() && xml.charAt(end + 1) == '\n') {
                end++;
            }
            return replace(start, end + 1, "");
        }
        return replace(element.start, element.end, "");
    }

    private String append(Element parent, String entry) {
        if (parent.content == parent.end) {
            return replace(parent.close, parent.end, ">" + entry + "</" + parent.qualifiedName + ">");
        }
        int start = parent.close;
        while (start > 0 && (xml.charAt(start - 1) == ' ' || xml.charAt(start - 1) == '\t')) {
            start--;
        }
        if (start > 0 && (xml.charAt(start - 1) == '\n' || xml.charAt(start - 1) == '\r')) {
            String indent = xml.substring(start, parent.close);
            String lineEnding = xml.contains("\r\n") ? "\r\n" : xml.contains("\n") ? "\n" : "\r";
            return replace(start, start, indent + "  " + entry + lineEnding);
        }
        return replace(parent.close, parent.close, entry);
    }

    private String replace(int start, int end, String value) {
        return xml.substring(0, start) + value + xml.substring(end);
    }

    private IOException ambiguous() {
        return new IOException("Der Versionseintrag ist nicht eindeutig bearbeitbar: " + path);
    }

    private static String tag(Element parent, String name, String text) {
        return wrap(parent, name, escape(text));
    }

    private static String wrap(Element parent, String name, String inner) {
        String qualified = parent.qualifiedName.substring(0, parent.qualifiedName.lastIndexOf(':') + 1) + name;
        return "<" + qualified + ">" + inner + "</" + qualified + ">";
    }

    private static String escape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    static final class Element {
        private final String uri;
        private final String name;
        private final String qualifiedName;
        private final int start;
        private final int content;
        private final List<Element> children = new ArrayList<>();
        private final StringBuilder text = new StringBuilder();
        private boolean dependencyList;
        private int close;
        private int end;

        Element(String uri, String name, String qualifiedName, int start, int content) {
            this.uri = uri;
            this.name = name;
            this.qualifiedName = qualifiedName;
            this.start = start;
            this.content = content;
        }

        Optional<Element> child(String name) {
            return children(name).stream().findFirst();
        }

        List<Element> children(String name) {
            return children.stream().filter(child -> child.name.equals(name) && child.uri.equals(uri)).toList();
        }

        String value(String name) {
            return child(name).map(child -> child.text.toString().strip()).orElse("");
        }
    }
}
