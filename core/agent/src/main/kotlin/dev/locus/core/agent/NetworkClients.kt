package dev.locus.core.agent

/**
 * The network clients that may talk to this phone's own servers, for [NetworkCommand]: curl, wget, httpie
 * (`http`, `https`, `xh`) and nc stay local when every target they're given is loopback
 * ([Loopback]) and nothing in the command can send the traffic elsewhere. Their options are read from a
 * list of the ones known to be harmless, so a proxy, a config file (`curl -K`, `wget -e`), `--resolve`,
 * `--connect-to`, a URL list (`wget -i`) or any option Locus doesn't know makes the command count as
 * reaching the network. With no target, only `--version` or `--help` is local.
 *
 * A client's own config read from its usual place (`~/.curlrc`, `~/.wgetrc`, a proxy variable set
 * earlier) isn't seen; neither is where a local server sends what it receives.
 */
internal object NetworkClients {
    val NAMES = setOf("curl", "wget", "wget2", "http", "https", "xh", "xhs", "httpie", "nc", "ncat", "netcat")

    /** [direct]: no wrapper that can send the traffic elsewhere ran it ([ShellWrappers.read]); otherwise loopback isn't exempt. */
    fun reach(name: String, label: String, args: List<String>, direct: Boolean): NetworkCommand.Reach? =
        NetworkCommand.Reach(label).takeUnless { direct && local(name, args) }

    private fun local(name: String, args: List<String>): Boolean {
        val read = read(args, SPECS.getValue(name))
        val targets = when (name) {
            "curl", "wget", "wget2" -> read?.targets?.takeIf { t -> t.all { Loopback.url(it) } }
            "nc", "ncat", "netcat" -> read?.takeIf { r -> r.values.all { v -> v.all(Char::isDigit) } }?.targets?.takeIf(::hostAndPorts)
            else -> read?.targets?.let(::httpTargets)?.takeIf { t -> t.all { Loopback.url(it, shorthand = true) } }
        }
        return targets != null && (targets.isNotEmpty() || read?.info == true)
    }

    /** nc's `host [port…]`: a loopback host, then only ports (`80`, `20-30`). */
    private fun hostAndPorts(words: List<String>): Boolean =
        words.firstOrNull()?.let(Loopback::host) == true && words.drop(1).all { PORTS.matches(it) || it.isNotEmpty() && Loopback.port(it) }

    /**
     * httpie's `[METHOD] URL [ITEM…]`: the items (`name=value`, `Header:value`) say what's sent, not where.
     * httpie reads an all-letter first word as the method when more follow (`http localhost evil.example`
     * goes to evil.example), so then both count.
     */
    private fun httpTargets(words: List<String>): List<String> = when {
        words.isEmpty() -> emptyList()
        words[0].uppercase() in METHODS -> words.drop(1).take(1)
        words.size > 1 && words[0].all(Char::isLetter) -> words.take(2)
        else -> words.take(1)
    }

    /** What [read] found: the targets (plain words and `--url`'s value), other options' values, and whether every option was an info one. */
    private class Read {
        val targets = mutableListOf<String>()
        val values = mutableListOf<String>()
        var options = 0
        var infoOnly = true
        val info: Boolean get() = options > 0 && infoOnly
    }

    /** Reads [args] by [spec]; null when an option isn't one [spec] has. */
    private fun read(args: List<String>, spec: Spec): Read? {
        val read = Read()
        var i = 0
        var options = true
        var used: Int? = 0
        while (used != null && i < args.size) {
            val a = args[i]
            used = when {
                !options || !a.startsWith("-") || a == "-" -> 1.also { read.targets += a }
                a == "--" -> 1.also { options = false }
                else -> option(a, args.getOrNull(i + 1), spec, read)
            }
            i += used ?: 0
        }
        return read.takeIf { used != null }
    }

    /** How many words option [a] (followed by [next]) takes, or null when [spec] doesn't have it. */
    private fun option(a: String, next: String?, spec: Spec, read: Read): Int? {
        read.options++
        if (a !in spec.info) read.infoOnly = false
        return when {
            a in spec.words -> 1
            a.startsWith("--") -> long(a, next, spec, read)
            else -> short(a, next, spec, read)
        }
    }

    private fun long(a: String, next: String?, spec: Spec, read: Read): Int? {
        val attached = if (spec.equals && '=' in a) a.substringAfter('=') else null
        val name = if (attached != null) a.substringBefore('=') else a
        val value = attached ?: next
        return when {
            name in spec.longFlags && attached == null -> 1
            name in spec.longValued && value != null -> (if (name in spec.targets) read.targets else read.values).add(value).let { if (attached == null) 2 else 1 }
            else -> null
        }
    }

    /** A bundle of short options (`-sSfL`, `-qO-`, `-XPOST`): a letter with a value takes the rest of the word or the next one. */
    private fun short(a: String, next: String?, spec: Spec, read: Read): Int? {
        var used: Int? = 1
        var j = 1
        // Index-based: the rest of the word is copied only for the letter that takes it, so a long bundle is linear.
        while (used != null && j < a.length) {
            val c = a[j]
            val last = j == a.length - 1
            j = if (c in spec.flags) j + 1 else a.length
            used = when {
                c in spec.flags -> used
                c in spec.valued -> (if (last) next else a.substring(a.indexOf(c, 1) + 1))?.let { read.values += it; if (last) 2 else 1 }
                else -> null
            }
        }
        return used
    }

    /**
     * A client's harmless options: [flags], short letters without a value; [valued], letters with one; [long],
     * `--name` without a value and `--name=` with one (after `=` in the same word only when [equals]);
     * [targets], long options whose value is a target; [words], whole short options (wget's `-nv`).
     */
    private class Spec(
        val flags: String,
        val valued: String,
        long: String,
        val info: Set<String> = emptySet(),
        val equals: Boolean = false,
        val targets: Set<String> = emptySet(),
        val words: Set<String> = emptySet(),
    ) {
        val longFlags = long.split(' ').filter { it.isNotEmpty() && !it.endsWith("=") }.toSet()
        val longValued = long.split(' ').filter { it.endsWith("=") }.map { it.dropLast(1) }.toSet()
    }

    private val CURL = Spec(
        "sSfLiIvkgN46OJRq#0123GjlaBnZMVh:", "XHdowmuAebcFTrCzYyDEtQ",
        "--silent --show-error --fail --fail-with-body --fail-early --location --include --head --verbose --insecure --globoff --no-buffer " +
            "--compressed --progress-bar --no-progress-meter --http1.0 --http1.1 --http2 --http2-prior-knowledge --http3 --http3-only " +
            "--remote-name --remote-name-all --remote-header-name --remote-time --create-dirs --get --no-keepalive --raw --ipv4 --ipv6 --disable " +
            "--parallel --tcp-nodelay --path-as-is --show-headers --digest --basic --anyauth --netrc --netrc-optional --list-only --append " +
            "--junk-session-cookies --trace-time --no-clobber --remove-on-error --suppress-connect-headers --tlsv1.2 --tlsv1.3 --tr-encoding " +
            "--retry-all-errors --retry-connrefused --next --version --help --manual " +
            "--data= --data-raw= --data-binary= --data-urlencode= --data-ascii= --json= --header= --request= --output= --output-dir= " +
            "--write-out= --max-time= --connect-timeout= --user= --user-agent= --referer= --cookie= --cookie-jar= --form= --form-string= " +
            "--upload-file= --range= --retry= --retry-delay= --retry-max-time= --limit-rate= --max-filesize= --cacert= --capath= --cert= " +
            "--key= --cert-type= --key-type= --dump-header= --trace= --trace-ascii= --stderr= --unix-socket= --abstract-unix-socket= " +
            "--max-redirs= --keepalive-time= --expect100-timeout= --oauth2-bearer= --etag-save= --etag-compare= --time-cond= --continue-at= " +
            "--speed-limit= --speed-time= --url-query= --parallel-max= --url=",
        info = setOf("--version", "-V", "--help", "-h", "--manual", "-M"),
        targets = setOf("--url"),
    )

    private val WGET = Spec(
        "qvdScNkKxE46Vh", "OoaPtTUwQ",
        "--quiet --verbose --no-verbose --server-response --spider --continue --timestamping --no-check-certificate --content-on-error " +
            "--save-headers --no-clobber --inet4-only --inet6-only --version --help --no-proxy --no-cache --show-progress --no-directories " +
            "--force-directories --no-host-directories --adjust-extension --ignore-length --no-dns-cache --keep-session-cookies " +
            "--auth-no-challenge --retry-connrefused " +
            "--output-document= --output-file= --append-output= --directory-prefix= --tries= --timeout= --header= --user-agent= --post-data= " +
            "--post-file= --method= --body-data= --body-file= --user= --password= --http-user= --http-password= --referer= --wait= " +
            "--waitretry= --limit-rate= --quota= --progress= --read-timeout= --connect-timeout= --dns-timeout= --save-cookies= " +
            "--load-cookies= --ca-certificate= --certificate= --private-key= --max-redirect= --compression=",
        info = setOf("--version", "-V", "--help", "-h"),
        equals = true,
        words = setOf("-nv", "-nc", "-nd", "-nH", "-np"),
    )

    private val HTTPIE = Spec(
        "vhbmjfFIqSdcx", "psoaAP",
        "--verbose --headers --body --meta --json --form --multipart --follow --ignore-stdin --quiet --stream --download --continue " +
            "--check-status --offline --all --compress --sorted --unsorted --version --help " +
            "--print= --pretty= --style= --output= --auth= --auth-type= --timeout= --max-redirects= --verify= --cert= --cert-key= --raw= " +
            "--boundary= --format-options= --response-charset= --response-mime= --session= --session-read-only= --max-headers=",
        info = setOf("--version", "--help"),
        equals = true,
    )

    /** nc's values (`-w 3`, `-p 8080`) must be numbers; listening (`-l`) serves anyone who connects, so it isn't here. */
    private val NC = Spec("zvnuNdDC46", "wqip", "", info = setOf("-h"))

    private val SPECS: Map<String, Spec> = buildMap {
        put("curl", CURL)
        put("wget", WGET)
        put("wget2", WGET)
        listOf("http", "https", "xh", "xhs", "httpie").forEach { put(it, HTTPIE) }
        listOf("nc", "ncat", "netcat").forEach { put(it, NC) }
    }

    private val METHODS = setOf("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS", "CONNECT", "TRACE")
    private val PORTS = Regex("[0-9]{1,5}(-[0-9]{1,5})?")
}
