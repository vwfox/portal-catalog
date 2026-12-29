// SPDX-License-Identifier: EPL-2.0

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import javax.xml.parsers.DocumentBuilderFactory;

import org.w3c.dom.Element;

/**
 * Builds and signs the catalogue of this repository, in the layout the portal's app store reads
 * (CatalogStore): {@code catalog.xmi} and {@code packages/<id>-<version>.xmi} with a detached
 * Ed25519 signature {@code .sig} (Base64 over the file's bytes, as Signatures in the app store).
 *
 * <pre>
 *   java tools/Catalog.java keygen NAME            key pair: keys/publisher.key (private, never committed),
 *                                                  publisher.pub and publisher.name (committed)
 *   java tools/Catalog.java keygen-source ID       key pair of the source: keys/source.key, source.pub, source.id
 *   java tools/Catalog.java build [--local-images] dist/catalog/ (signed packages, signed index.xmi),
 *                                                  dist/trust/publisher.xmi, dist/source.xmi, dist/SHA256SUMS
 *   java tools/Catalog.java verify                 checks index and packages in dist/ against source.pub and publisher.pub
 *   java tools/Catalog.java digest REF...          the digest the registry serves for each image, as build pins it
 * </pre>
 *
 * The index (ADR-0007, 2) lists every package with its SHA-256 and carries a sequence, higher with
 * every build (SEQUENCE, default: the time in seconds); a portal never takes a lower one. It is
 * signed with the key of the source, which is not the publisher's: the index says "this is the
 * current list", the publisher's signature "this package is genuine". EXPIRES_DAYS gives the index
 * an expiry, after which a portal shows the source as stale. CATALOG_URL is written into
 * dist/source.xmi, the entry an operator puts into the portal's sources.xmi.
 *
 * A package names its images as {@code image:REF}; build pins each to a digest before signing,
 * because the app store accepts only images pinned by digest. Without --local-images the image is
 * pinned to the digest its registry serves for the tag, read from the registry itself (for a
 * multi-arch image the index, whose manifests must all be there): only what can be pulled is
 * signed. With --local-images it is pinned to the local image id, for a portal on the same machine.
 *
 * A package's UI module (uiModules: a zip with manifest.json and the module's files) names its
 * file as {@code sha256="file:PATH"}, PATH relative to the repository root or absolute; ${VAR}
 * or ${VAR:-default} in it is taken from the environment. build puts the zip into dist/catalog/repository/ in Maven
 * layout under the module's artifact coordinates, where a portal that has the source takes it
 * from (beside the index), and writes its SHA-256 into the package before signing.
 *
 * Run from the repository root. CONTAINER_ENGINE chooses podman (default) or docker.
 */
public class Catalog {

	private static final String ALGORITHM = "Ed25519";
	private static final Pattern IMAGE = Pattern.compile("image=\"image:([^\"]+)\"");
	private static final Pattern UI_MODULE = Pattern.compile("<uiModules\\b[^>]*>");
	private static final Pattern ATTRIBUTE = Pattern.compile("\\b(artifact|sha256)=\"([^\"]*)\"");
	private static final Pattern VARIABLE = Pattern.compile("\\$\\{([A-Z_][A-Z0-9_]*)(?::-([^}]*))?\\}");

	private static final Path ROOT = Path.of("").toAbsolutePath();
	private static final Path KEY = ROOT.resolve("keys/publisher.key");
	private static final Path PUB = ROOT.resolve("publisher.pub");
	private static final Path NAME = ROOT.resolve("publisher.name");
	private static final Path DIST = ROOT.resolve("dist");
	private static final Path SOURCE_KEY = ROOT.resolve("keys/source.key");
	private static final Path SOURCE_PUB = ROOT.resolve("source.pub");
	private static final Path SOURCE_ID = ROOT.resolve("source.id");
	private static final String NAMESPACES = "xmi:version=\"2.0\" xmlns:xmi=\"http://www.omg.org/XMI\" xmlns:app=\"https://iwoms.org/portal/app/1.0\"";

	public static void main(String[] args) throws Exception {
		String command = args.length == 0 ? "" : args[0];
		try {
			switch (command) {
				case "keygen" -> keygen(args.length > 1 ? String.join(" ", List.of(args).subList(1, args.length)) : null);
				case "keygen-source" -> keygenSource(args.length > 1 ? args[1] : null);
				case "build" -> build(List.of(args).contains("--local-images"));
				case "verify" -> verify();
				case "digest" -> {
					for (String reference : List.of(args).subList(1, args.length)) {
						System.out.println(registryImage(reference));
					}
				}
				default -> {
					System.err.println("usage: java tools/Catalog.java keygen NAME | keygen-source ID | build [--local-images] | verify | digest REF...");
					System.exit(2);
				}
			}
		} catch (IllegalStateException e) {
			System.err.println("error: " + e.getMessage());
			System.exit(1);
		}
	}

	// ------------------------------------------------------------------------------------ keygen

	static void keygen(String name) throws Exception {
		if (name == null || name.isBlank()) {
			throw new IllegalStateException("keygen needs the publisher's name, as the app store shows it");
		}
		if (Files.exists(KEY)) {
			throw new IllegalStateException(KEY + " exists; a new key would make the published packages unverifiable");
		}
		KeyPair pair = KeyPairGenerator.getInstance(ALGORITHM).generateKeyPair();
		Files.createDirectories(KEY.getParent());
		Files.writeString(KEY, Base64.getEncoder().encodeToString(pair.getPrivate().getEncoded()));
		Files.setPosixFilePermissions(KEY, PosixFilePermissions.fromString("rw-------"));
		Files.writeString(PUB, Base64.getEncoder().encodeToString(pair.getPublic().getEncoded()) + "\n");
		Files.writeString(NAME, name.strip() + "\n");
		System.out.println("publisher " + name.strip() + ": private key " + ROOT.relativize(KEY) + " (keep it out of git), public key "
				+ ROOT.relativize(PUB));
	}

	static void keygenSource(String id) throws Exception {
		if (id == null || !id.matches("[a-z][a-z0-9-]{1,30}")) {
			throw new IllegalStateException("keygen-source needs the id of the source: lower case letters, digits, hyphens (e.g. vwfox)");
		}
		if (Files.exists(SOURCE_KEY)) {
			throw new IllegalStateException(SOURCE_KEY + " exists; a new key would make every portal that added this source refuse it");
		}
		KeyPair pair = KeyPairGenerator.getInstance(ALGORITHM).generateKeyPair();
		Files.createDirectories(SOURCE_KEY.getParent());
		Files.writeString(SOURCE_KEY, Base64.getEncoder().encodeToString(pair.getPrivate().getEncoded()));
		Files.setPosixFilePermissions(SOURCE_KEY, PosixFilePermissions.fromString("rw-------"));
		Files.writeString(SOURCE_PUB, Base64.getEncoder().encodeToString(pair.getPublic().getEncoded()) + "\n");
		Files.writeString(SOURCE_ID, id + "\n");
		System.out.println("source " + id + ": private key " + ROOT.relativize(SOURCE_KEY) + " (keep it out of git), public key "
				+ ROOT.relativize(SOURCE_PUB));
	}

	// ------------------------------------------------------------------------------------- build

	static void build(boolean localImages) throws Exception {
		PrivateKey key = privateKey(KEY, "keygen NAME");
		String publicKey = Files.readString(PUB).strip();
		String name = Files.readString(NAME).strip();
		PrivateKey sourceKey = privateKey(SOURCE_KEY, "keygen-source ID");
		String sourcePublicKey = Files.readString(SOURCE_PUB).strip();
		String sourceId = Files.readString(SOURCE_ID).strip();
		if (!verify("check".getBytes(StandardCharsets.UTF_8), sign("check".getBytes(StandardCharsets.UTF_8), sourceKey), sourcePublicKey)) {
			throw new IllegalStateException("keys/source.key does not belong to source.pub");
		}
		if (sourcePublicKey.equals(publicKey)) {
			throw new IllegalStateException("the source and the publisher need two keys");
		}
		if (!verify("check".getBytes(StandardCharsets.UTF_8), sign("check".getBytes(StandardCharsets.UTF_8), key), publicKey)) {
			throw new IllegalStateException("keys/publisher.key does not belong to publisher.pub");
		}

		// dist/ itself stays: a web server that has it mounted would otherwise keep the old, deleted one
		clear(DIST);
		Path catalog = DIST.resolve("catalog");
		Files.createDirectories(catalog.resolve("packages"));
		Files.copy(ROOT.resolve("catalog.xmi"), catalog.resolve("catalog.xmi"));

		List<String> ids = new ArrayList<>();
		List<String> entries = new ArrayList<>();
		List<String> sums = new ArrayList<>();
		sums.add(sum(catalog.resolve("catalog.xmi")));
		for (Path descriptor : descriptors()) {
			String text = Files.readString(descriptor);
			Element root = DocumentBuilderFactory.newInstance().newDocumentBuilder()
					.parse(new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8))).getDocumentElement();
			String id = root.getAttribute("id");
			String version = root.getAttribute("version");
			if (!"app:AppPackage".equals(root.getTagName()) || id.isBlank() || version.isBlank()) {
				throw new IllegalStateException(ROOT.relativize(descriptor) + " is not a package with id and version");
			}
			if (!"application".equals(root.getAttribute("kind"))) {
				throw new IllegalStateException(id + ": this catalogue publishes applications only; systems and platforms come from the portal's publisher");
			}
			if (ids.contains(id)) {
				throw new IllegalStateException("two packages with the id " + id);
			}
			ids.add(id);

			String pinned = uiModules(id, pinImages(id, text, localImages), catalog, sums);
			Path file = catalog.resolve("packages").resolve(id + "-" + version + ".xmi");
			byte[] bytes = pinned.getBytes(StandardCharsets.UTF_8);
			Files.write(file, bytes);
			Files.writeString(file.resolveSibling(file.getFileName() + ".sig"), sign(bytes, key));
			sums.add(sum(file));
			entries.add("  <entries id=\"" + escape(id) + "\" version=\"" + escape(version) + "\" path=\"packages/" + escape(id) + "-" + escape(version)
					+ ".xmi\" sha256=\"" + sha256(bytes) + "\"/>\n");
			System.out.println("signed " + ROOT.relativize(file));
		}

		long sequence = System.getenv("SEQUENCE") == null ? java.time.Instant.now().getEpochSecond() : Long.parseLong(System.getenv("SEQUENCE").strip());
		java.time.Instant issued = java.time.Instant.now().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
		String expires = System.getenv("EXPIRES_DAYS") == null ? null
				: issued.plus(java.time.Duration.ofDays(Long.parseLong(System.getenv("EXPIRES_DAYS").strip()))).toString();
		Path index = catalog.resolve("index.xmi");
		byte[] indexBytes = index(sourceId, sequence, issued.toString(), expires, Files.readString(ROOT.resolve("catalog.xmi")), entries)
				.getBytes(StandardCharsets.UTF_8);
		Files.write(index, indexBytes);
		Files.writeString(index.resolveSibling("index.xmi.sig"), sign(indexBytes, sourceKey));
		sums.add(sum(index));
		System.out.println("index of source " + sourceId + ", sequence " + sequence + (expires == null ? "" : ", expires " + expires));

		Path source = DIST.resolve("source.xmi");
		String url = System.getenv("CATALOG_URL") == null ? "https://example.org/catalog/" : System.getenv("CATALOG_URL").strip();
		Files.writeString(source, sourceEntry(sourceId, url, sourcePublicKey, name, ids));
		sums.add(sum(source));

		Path trust = DIST.resolve("trust/publisher.xmi");
		Files.createDirectories(trust.getParent());
		Files.writeString(trust, trustStore(name, publicKey, ids));
		sums.add(sum(trust));
		Files.write(DIST.resolve("SHA256SUMS"), sums);
		System.out.println(ids.size() + " package(s) in " + ROOT.relativize(catalog) + ", publisher for the trust store in " + ROOT.relativize(trust));
	}

	/** apps/<id>/<id>.xmi, in a stable order. */
	static List<Path> descriptors() throws IOException {
		try (Stream<Path> apps = Files.list(ROOT.resolve("apps"))) {
			return apps.filter(Files::isDirectory).sorted().map(dir -> dir.resolve(dir.getFileName() + ".xmi")).filter(Files::isRegularFile).toList();
		}
	}

	/** Replaces every image="image:REF" by the image pinned to its digest. */
	static String pinImages(String id, String text, boolean localImages) throws Exception {
		Matcher matcher = IMAGE.matcher(text);
		StringBuilder out = new StringBuilder();
		while (matcher.find()) {
			String reference = matcher.group(1);
			String pinned = localImages ? localImage(reference) : registryImage(reference);
			System.out.println("  " + id + ": " + reference + " -> " + pinned);
			matcher.appendReplacement(out, Matcher.quoteReplacement("image=\"" + pinned + "\""));
		}
		matcher.appendTail(out);
		Matcher image = Pattern.compile("image=\"([^\"]*)\"").matcher(out);
		while (image.find()) {
			String value = image.group(1);
			if (!value.contains("@sha256:") && !value.startsWith("sha256:")) {
				throw new IllegalStateException(id + ": image not pinned by digest: " + value + " (write it as image:REF)");
			}
		}
		return out.toString();
	}

	/**
	 * Every uiModules with sha256="file:PATH": the zip into the catalogue's repository, its digest
	 * into the package. A module without artifact, or with a digest already given, stays as it is.
	 */
	static String uiModules(String id, String text, Path catalog, List<String> sums) throws Exception {
		Matcher module = UI_MODULE.matcher(text);
		StringBuilder out = new StringBuilder();
		while (module.find()) {
			String element = module.group();
			String artifact = null;
			String file = null;
			Matcher attribute = ATTRIBUTE.matcher(element);
			while (attribute.find()) {
				if (attribute.group(1).equals("artifact")) {
					artifact = attribute.group(2);
				} else if (attribute.group(2).startsWith("file:")) {
					file = attribute.group(2).substring("file:".length());
				}
			}
			if (file != null) {
				if (artifact == null || artifact.isBlank()) {
					throw new IllegalStateException(id + ": a UI module with sha256=\"file:…\" needs its artifact coordinates");
				}
				Path zip = ROOT.resolve(expand(id, file));
				if (!Files.isRegularFile(zip)) {
					throw new IllegalStateException(id + ": the UI module's file is not there: " + zip + " (build it first)");
				}
				byte[] bytes = Files.readAllBytes(zip);
				Path target = catalog.resolve("repository").resolve(mavenPath(artifact));
				Files.createDirectories(target.getParent());
				Files.write(target, bytes);
				sums.add(sum(target));
				String digest = sha256(bytes);
				System.out.println("  " + id + ": " + artifact + " <- " + zip + " (" + digest + ")");
				element = element.replace("sha256=\"file:" + file + "\"", "sha256=\"" + digest + "\"");
			}
			module.appendReplacement(out, Matcher.quoteReplacement(element));
		}
		module.appendTail(out);
		return out.toString();
	}

	/** ${VAR} or ${VAR:-default} from the environment; a variable without value or default is an error. */
	static String expand(String id, String value) {
		Matcher variable = VARIABLE.matcher(value);
		StringBuilder out = new StringBuilder();
		while (variable.find()) {
			String set = System.getenv(variable.group(1));
			if (set == null || set.isBlank()) {
				set = variable.group(2);
			}
			if (set == null || set.isBlank()) {
				throw new IllegalStateException(id + ": " + variable.group(1) + " is not set (" + value + ")");
			}
			variable.appendReplacement(out, Matcher.quoteReplacement(set));
		}
		variable.appendTail(out);
		return out.toString();
	}

	/** group:artifact:version[:type[:classifier]] as a path in Maven layout, as the app store reads it. */
	static String mavenPath(String gav) {
		String[] parts = gav.split(":");
		if (parts.length < 3 || parts.length > 5 || List.of(parts).stream().anyMatch(p -> p.isBlank() || !p.matches("[A-Za-z0-9._-]+"))) {
			throw new IllegalStateException("not Maven coordinates: " + gav);
		}
		String type = parts.length > 3 ? parts[3] : "jar";
		String classifier = parts.length > 4 ? "-" + parts[4] : "";
		return parts[0].replace('.', '/') + "/" + parts[1] + "/" + parts[2] + "/" + parts[1] + "-" + parts[2] + classifier + "." + type;
	}

	/** What a manifest request accepts: a multi-arch index first, else a single image's manifest. */
	private static final String MANIFESTS = "application/vnd.oci.image.index.v1+json, application/vnd.docker.distribution.manifest.list.v2+json, "
			+ "application/vnd.oci.image.manifest.v1+json, application/vnd.docker.distribution.manifest.v2+json";
	private static final HttpClient HTTP = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NORMAL).connectTimeout(Duration.ofSeconds(20)).build();

	/**
	 * The digest of the image as its registry serves it, REPOSITORY@sha256:…: the SHA-256 of the
	 * manifest the tag names, read from the registry, not from the local copy (whose RepoDigests may
	 * name a digest the engine computed itself and the registry never had, found on 29.12.2026). For a
	 * multi-arch image it is the index; every manifest the index names must be there.
	 */
	static String registryImage(String reference) throws Exception {
		String[] parts = registryParts(reference);
		String base = "https://" + parts[0] + "/v2/" + parts[1];
		HttpResponse<byte[]> response = registryGet(parts[0], parts[1], base + "/manifests/" + parts[2]);
		if (response.statusCode() != 200) {
			throw new IllegalStateException(reference + ": the registry answers " + response.statusCode() + " (pushed? readable for this machine?)");
		}
		byte[] manifest = response.body();
		String digest = "sha256:" + sha256(manifest);
		String told = response.headers().firstValue("Docker-Content-Digest").orElse(digest);
		if (!told.equals(digest)) {
			throw new IllegalStateException(reference + ": the registry names " + told + " for a manifest whose SHA-256 is " + digest);
		}
		String text = new String(manifest, StandardCharsets.UTF_8);
		if (text.contains("\"manifests\"")) {
			List<String> platforms = new ArrayList<>();
			Matcher child = Pattern.compile("\"digest\"\\s*:\\s*\"(sha256:[0-9a-f]{64})\"[^}]*?\"platform\"\\s*:\\s*\\{([^}]*)\\}").matcher(text);
			while (child.find()) {
				String platform = field(child.group(2), "os") + "/" + field(child.group(2), "architecture");
				int code = registryGet(parts[0], parts[1], base + "/manifests/" + child.group(1)).statusCode();
				if (code != 200) {
					throw new IllegalStateException(reference + ": the index names " + child.group(1) + " for " + platform + ", the registry answers " + code);
				}
				if (!platform.startsWith("unknown/")) { // attestations
					platforms.add(platform);
				}
			}
			System.out.println("  " + reference + ": index for " + String.join(", ", platforms));
		} else {
			System.out.println("  " + reference + ": one platform only (no index)");
		}
		return repository(reference) + "@" + digest;
	}

	private static String field(String json, String name) {
		Matcher value = Pattern.compile("\"" + name + "\"\\s*:\\s*\"([^\"]*)\"").matcher(json);
		return value.find() ? value.group(1) : "unknown";
	}

	/** registry host, repository, tag or digest of REF; docker.io's images as Docker Hub names them. */
	static String[] registryParts(String reference) {
		String name = reference;
		String tag = "latest";
		if (name.contains("@")) {
			tag = name.substring(name.indexOf('@') + 1);
			name = name.substring(0, name.indexOf('@'));
		} else if (name.lastIndexOf(':') > name.lastIndexOf('/')) {
			tag = name.substring(name.lastIndexOf(':') + 1);
			name = name.substring(0, name.lastIndexOf(':'));
		}
		String first = name.contains("/") ? name.substring(0, name.indexOf('/')) : "";
		boolean host = first.contains(".") || first.contains(":") || first.equals("localhost");
		String registry = host ? first : "docker.io";
		String repository = host ? name.substring(first.length() + 1) : name;
		if (registry.equals("docker.io")) {
			registry = "registry-1.docker.io";
			repository = repository.contains("/") ? repository : "library/" + repository;
		}
		return new String[] { registry, repository, tag };
	}

	/** A GET of the registry; on 401 with the bearer token its realm hands out (anonymous, or with the engine's login). */
	static HttpResponse<byte[]> registryGet(String registry, String repository, String url) throws Exception {
		HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url)).header("Accept", MANIFESTS).timeout(Duration.ofSeconds(60));
		HttpResponse<byte[]> response = HTTP.send(request.build(), HttpResponse.BodyHandlers.ofByteArray());
		String challenge = response.headers().firstValue("WWW-Authenticate").orElse("");
		if (response.statusCode() != 401 || !challenge.regionMatches(true, 0, "Bearer ", 0, 7)) {
			return response;
		}
		String realm = field(challenge.replace("=", ":").replaceAll("(\\w+):\"", "\"$1\":\""), "realm");
		String service = field(challenge.replace("=", ":").replaceAll("(\\w+):\"", "\"$1\":\""), "service");
		String scope = "repository:" + repository + ":pull";
		HttpRequest.Builder token = HttpRequest.newBuilder(URI.create(realm + "?service=" + URLEncoder.encode(service, StandardCharsets.UTF_8)
				+ "&scope=" + URLEncoder.encode(scope, StandardCharsets.UTF_8))).timeout(Duration.ofSeconds(30));
		String login = engineLogin(registry);
		if (login != null) {
			token.header("Authorization", "Basic " + login);
		}
		String answer = new String(HTTP.send(token.build(), HttpResponse.BodyHandlers.ofByteArray()).body(), StandardCharsets.UTF_8);
		String bearer = field(answer, "token");
		if (bearer.equals("unknown")) {
			bearer = field(answer, "access_token");
		}
		return HTTP.send(request.header("Authorization", "Bearer " + bearer).build(), HttpResponse.BodyHandlers.ofByteArray());
	}

	/** The engine's stored login for the registry (auth.json of podman, config.json of docker), Base64 user:secret; null without one. */
	static String engineLogin(String registry) throws IOException {
		List<Path> files = new ArrayList<>();
		for (String variable : List.of("REGISTRY_AUTH_FILE")) {
			if (System.getenv(variable) != null) {
				files.add(Path.of(System.getenv(variable)));
			}
		}
		if (System.getenv("XDG_RUNTIME_DIR") != null) {
			files.add(Path.of(System.getenv("XDG_RUNTIME_DIR"), "containers", "auth.json"));
		}
		String home = System.getProperty("user.home");
		files.add(Path.of(home, ".config", "containers", "auth.json"));
		files.add(Path.of(home, ".docker", "config.json"));
		String key = registry.equals("registry-1.docker.io") ? "(?:https://index\\.docker\\.io/v1/|docker\\.io)" : Pattern.quote(registry);
		Pattern entry = Pattern.compile("\"" + key + "\"\\s*:\\s*\\{[^}]*\"auth\"\\s*:\\s*\"([^\"]+)\"");
		for (Path file : files) {
			if (Files.isReadable(file)) {
				Matcher found = entry.matcher(Files.readString(file));
				if (found.find()) {
					return found.group(1);
				}
			}
		}
		return null;
	}

	/** The local image id, sha256:…, for a portal on the machine the image was built on. */
	static String localImage(String reference) throws Exception {
		String id = run(engine(), "image", "inspect", "--format", "{{.Id}}", reference).strip();
		return id.startsWith("sha256:") ? id : "sha256:" + id;
	}

	/** ghcr.io/vwfox/habits:0.1.0 -> ghcr.io/vwfox/habits (a port in the host is not a tag). */
	static String repository(String reference) {
		String withoutDigest = reference.contains("@") ? reference.substring(0, reference.indexOf('@')) : reference;
		int slash = withoutDigest.lastIndexOf('/');
		int colon = withoutDigest.lastIndexOf(':');
		return colon > slash ? withoutDigest.substring(0, colon) : withoutDigest;
	}

	/** The index, as the app store reads it (CatalogIndex): the head of catalog.xmi and an entry per package. */
	static String index(String source, long sequence, String issued, String expires, String catalogXmi, List<String> entries) throws Exception {
		Element head = DocumentBuilderFactory.newInstance().newDocumentBuilder()
				.parse(new ByteArrayInputStream(catalogXmi.getBytes(StandardCharsets.UTF_8))).getDocumentElement();
		int open = catalogXmi.indexOf('>', catalogXmi.indexOf("<app:Catalog")) + 1;
		int close = catalogXmi.lastIndexOf("</app:Catalog>");
		if (!"app:Catalog".equals(head.getTagName()) || open <= 0 || close < open) {
			throw new IllegalStateException("catalog.xmi is not a catalogue (app:Catalog)");
		}
		StringBuilder xml = new StringBuilder("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
		xml.append("<app:CatalogIndex ").append(NAMESPACES).append(" source=\"").append(escape(source)).append("\" sequence=\"").append(sequence)
				.append("\" issued=\"").append(issued).append("\"");
		if (expires != null) {
			xml.append(" expires=\"").append(expires).append("\"");
		}
		xml.append(">\n  <catalog name=\"").append(escape(head.getAttribute("name"))).append("\">");
		xml.append(catalogXmi, open, close).append("</catalog>\n");
		entries.forEach(xml::append);
		return xml.append("</app:CatalogIndex>\n").toString();
	}

	/** The entry of this source for a portal's sources.xmi: what the operator adds, after checking the key. */
	static String sourceEntry(String id, String url, String indexKey, String publisher, List<String> ids) {
		StringBuilder xml = new StringBuilder("""
				<?xml version="1.0" encoding="UTF-8"?>
				<!-- This catalogue as a source of a portal (ADR-0007): the entry for sources.xmi in the app
				     store's data directory. The publisher must also be in the portal's trust-operator.xmi
				     (dist/trust/publisher.xmi). Compare indexKey with the key the publisher announces
				     elsewhere before adding it: the portal takes it as given. -->
				""");
		xml.append("<app:CatalogSources ").append(NAMESPACES).append(">\n");
		xml.append("  <sources id=\"").append(escape(id)).append("\" label=\"").append(escape(publisher)).append("\" kind=\"http\" location=\"")
				.append(escape(url)).append("\" indexKey=\"").append(indexKey).append("\" refreshMinutes=\"60\">\n");
		xml.append("    <publishers>").append(escape(publisher)).append("</publishers>\n");
		for (String packageId : ids) {
			xml.append("    <scopes>").append(escape(packageId)).append("</scopes>\n");
		}
		return xml.append("  </sources>\n</app:CatalogSources>\n").toString();
	}

	static String trustStore(String name, String publicKey, List<String> ids) {
		StringBuilder xml = new StringBuilder("""
				<?xml version="1.0" encoding="UTF-8"?>
				<!-- The publisher of this catalogue, for the trust store of a portal (trust.xmi): it may sign
				     these applications and nothing else, no system or platform packages. -->
				<app:TrustStore xmi:version="2.0" xmlns:xmi="http://www.omg.org/XMI" xmlns:app="https://iwoms.org/portal/app/1.0">
				""");
		xml.append("  <publishers name=\"").append(escape(name)).append("\" publicKey=\"").append(publicKey).append("\"");
		if (ids.isEmpty()) {
			xml.append("/>\n");
		} else {
			xml.append(">\n");
			for (String id : ids) {
				xml.append("    <scopes>").append(escape(id)).append("</scopes>\n");
			}
			xml.append("  </publishers>\n");
		}
		return xml.append("</app:TrustStore>\n").toString();
	}

	// ------------------------------------------------------------------------------------ verify

	static void verify() throws Exception {
		String publicKey = Files.readString(PUB).strip();
		Path packages = DIST.resolve("catalog/packages");
		if (!Files.isDirectory(packages)) {
			throw new IllegalStateException("nothing built yet: java tools/Catalog.java build");
		}
		Path index = DIST.resolve("catalog/index.xmi");
		Path indexSig = index.resolveSibling("index.xmi.sig");
		if (!Files.isRegularFile(indexSig) || !verify(Files.readAllBytes(index), Files.readString(indexSig), Files.readString(SOURCE_PUB).strip())) {
			throw new IllegalStateException("dist/catalog/index.xmi: the signature does not check out against source.pub");
		}
		Matcher entry = Pattern.compile("<entries id=\"[^\"]*\" version=\"[^\"]*\" path=\"([^\"]*)\" sha256=\"([0-9a-f]{64})\"/>")
				.matcher(Files.readString(index));
		int entries = 0;
		while (entry.find()) {
			if (!sha256(Files.readAllBytes(DIST.resolve("catalog").resolve(entry.group(1)))).equals(entry.group(2))) {
				throw new IllegalStateException(entry.group(1) + ": does not match the index");
			}
			entries++;
		}
		int count = 0;
		try (Stream<Path> files = Files.list(packages)) {
			for (Path file : files.filter(f -> f.toString().endsWith(".xmi")).sorted().toList()) {
				Path sig = file.resolveSibling(file.getFileName() + ".sig");
				if (!Files.isRegularFile(sig) || !verify(Files.readAllBytes(file), Files.readString(sig), publicKey)) {
					throw new IllegalStateException(ROOT.relativize(file) + ": the signature does not check out against publisher.pub");
				}
				count++;
			}
		}
		for (String line : Files.readAllLines(DIST.resolve("SHA256SUMS"))) {
			String[] parts = line.split("  ", 2);
			if (!sha256(Files.readAllBytes(DIST.resolve(parts[1]))).equals(parts[0])) {
				throw new IllegalStateException(parts[1] + ": changed since the build");
			}
		}
		if (entries != count) {
			throw new IllegalStateException("the index names " + entries + " package(s), dist/ has " + count);
		}
		System.out.println(count + " package(s) signed by " + Files.readString(NAME).strip() + ", index of source " + Files.readString(SOURCE_ID).strip()
				+ " signed, checksums unchanged");
	}

	// ------------------------------------------------------------------------------------- utils

	static PrivateKey privateKey(Path file, String keygen) throws Exception {
		if (!Files.isRegularFile(file)) {
			throw new IllegalStateException("no key " + ROOT.relativize(file) + ": java tools/Catalog.java " + keygen + ", or put the key there");
		}
		byte[] der = Base64.getDecoder().decode(Files.readString(file).strip());
		return KeyFactory.getInstance(ALGORITHM).generatePrivate(new PKCS8EncodedKeySpec(der));
	}

	static String sign(byte[] content, PrivateKey key) throws GeneralSecurityException {
		Signature signature = Signature.getInstance(ALGORITHM);
		signature.initSign(key);
		signature.update(content);
		return Base64.getEncoder().encodeToString(signature.sign());
	}

	static boolean verify(byte[] content, String signatureBase64, String publicKeyBase64) {
		try {
			PublicKey key = KeyFactory.getInstance(ALGORITHM).generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(publicKeyBase64.strip())));
			Signature signature = Signature.getInstance(ALGORITHM);
			signature.initVerify(key);
			signature.update(content);
			return signature.verify(Base64.getDecoder().decode(signatureBase64.strip()));
		} catch (GeneralSecurityException | IllegalArgumentException e) {
			return false;
		}
	}

	static String sum(Path file) throws Exception {
		return sha256(Files.readAllBytes(file)) + "  " + DIST.relativize(file);
	}

	static String sha256(byte[] bytes) throws Exception {
		return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
	}

	static String escape(String value) {
		return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
	}

	static String engine() {
		String engine = System.getenv("CONTAINER_ENGINE");
		return engine == null || engine.isBlank() ? "podman" : engine;
	}

	static String run(String... command) throws Exception {
		Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
		String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
		if (process.waitFor() != 0) {
			throw new IllegalStateException(String.join(" ", command) + " failed: " + output.strip());
		}
		return output;
	}

	/** Deletes what is in the directory and keeps the directory. */
	static void clear(Path dir) throws IOException {
		if (!Files.isDirectory(dir)) {
			return;
		}
		try (Stream<Path> files = Files.list(dir)) {
			for (Path file : files.toList()) {
				deleteRecursively(file);
			}
		}
	}

	static void deleteRecursively(Path dir) throws IOException {
		if (!Files.exists(dir)) {
			return;
		}
		try (Stream<Path> files = Files.walk(dir)) {
			for (Path file : files.sorted(Comparator.reverseOrder()).toList()) {
				Files.delete(file);
			}
		}
	}

}
