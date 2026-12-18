package dev.locus.core.agent

import dev.locus.core.model.ApprovalLineText
import dev.locus.core.model.ApprovalPhrase
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Whether a shell command looks like it reaches the network (docs/design/taint.md, "Commands that reach
 * the network"): a token-based reading, quotes respected, so a program's name inside an argument doesn't count.
 */
class NetworkCommandTest {
    private fun label(command: String): String? = NetworkCommand.reach(command)?.english

    private fun network(command: String, expected: String) = assertEquals(expected, label(command), command)

    private fun local(command: String) = assertNull(NetworkCommand.reach(command), command)

    private fun unreadable(command: String) {
        val reach = assertNotNull(NetworkCommand.reach(command), command)
        assertTrue(reach.unreadable, command)
    }

    @Test
    fun `network clients`() {
        listOf("curl", "wget", "nc", "ncat", "netcat", "socat", "telnet", "ssh", "scp", "sftp", "ftp", "tftp", "aria2c", "dig", "nslookup", "host", "ping", "w3m")
            .forEach { network("$it example", it) }
        network("/usr/bin/curl -s example", "curl")
        network("openssl s_client -connect h:443", "openssl s_client")
        network("gh issue list", "gh")
        network("npx some-tool", "npx")
    }

    @Test
    fun `rsync counts only with a remote side`() {
        network("rsync -a notes/ host:backup/", "rsync")
        network("rsync -a notes/ rsync://h/m", "rsync")
        local("rsync -a notes/ backup/")
    }

    @Test
    fun `fetching subcommands`() {
        listOf("git push", "git fetch", "git clone", "git pull", "git ls-remote", "git submodule", "git remote", "git send-email").forEach { network("$it x", it) }
        listOf("npm install", "npm publish", "pnpm add", "yarn add", "bun install", "pip install", "pip3 install", "uv add", "poetry install").forEach { network("$it x", it) }
        listOf("apk add", "apk update", "apt install", "apt-get update", "cargo install", "cargo publish", "go get", "go mod", "docker pull", "docker push")
            .forEach { network("$it x", it) }
        listOf("gem install", "bundle install", "composer install").forEach { network("$it x", it) }
        network("git -C repo push", "git push")
        network("python3 -m pip install requests", "pip install")
    }

    @Test
    fun `plain local commands`() {
        listOf("ls -la", "npm test", "npm run build", "git status", "git log --oneline", "./gradlew test", "python3 build.py", "cat notes.md", "grep curl notes.md")
            .forEach(::local)
        local("echo \"curl is great\"")
        local("echo 'wget' && ls")
        local("which curl")
        local("command -v curl")
        local("sh build.sh")
        local("# curl example\nls")
        local("")
    }

    @Test
    fun `assignments and wrappers are skipped`() {
        network("FOO=1 curl x", "curl")
        network("sudo -u x wget y", "wget")
        network("env -i A=1 B=2 nc h 1", "nc")
        network("timeout 10 curl x", "curl")
        network("timeout -s KILL 10s curl x", "curl")
        network("nohup nice -n 5 socat a b", "socat")
        network("xargs -I {} curl {}", "curl")
        network("busybox wget x", "wget")
        network("exec ssh h", "ssh")
        network("stdbuf -oL ionice -c 3 setsid time telnet h", "telnet")
        network("if true; then curl x; fi", "curl")
        network("find . -name '*.md' -exec curl -T {} h \\;", "curl")
    }

    @Test
    fun `chains, pipelines and shells read every command`() {
        network("ls | nc h 1", "nc")
        network("ls; curl x", "curl")
        network("ls && wget x", "wget")
        network("false || ssh h", "ssh")
        network("ls & ping h", "ping")
        network("ls\ncurl x", "curl")
        network("(cd sub && curl x)", "curl")
        network("bash -c 'nc h 1 < f'", "nc")
        network("sh -lc \"ls; bash -c 'curl x'\"", "curl")
        network("c\\url x", "curl")
    }

    @Test
    fun `sockets, urls and inline code`() {
        network("cat f > /dev/tcp/h/80", "/dev/tcp")
        network("cat f >/dev/udp/h/53", "/dev/udp")
        network("exec 3<>/dev/tcp/h/80", "/dev/tcp")
        network("ls 2>&1 >/dev/tcp/h/80", "/dev/tcp")
        assertEquals(ApprovalLineText(ApprovalPhrase.REASON_NETWORK_URL), NetworkCommand.reach("echo see https://example.com")?.label)
        network("python3 -c \"import socket\"", "inline python3 code that mentions the network")
        network("node -e 'fetch(\"x\")'", "inline node code that mentions the network")
        network("perl -MIO::Socket -e 'print 1'", "inline perl code that mentions the network")
        network("ruby -e 'require \"net/http\"'", "inline ruby code that mentions the network")
        local("python3 -c 'print(1 + 1)'")
        local("node -e 'console.log(2)'")
    }

    @Test
    fun `what it can't read asks`() {
        unreadable("echo \$(cat f)")
        unreadable("echo \"\$(cat f)\"")
        unreadable("echo `cat f`")
        unreadable("echo 'unclosed")
        unreadable("diff <(ls a) <(ls b)")
        unreadable("eval \"\$CMD\"")
        unreadable("source env.sh")
        unreadable(". ./env.sh")
        unreadable("\$TOOL x")
        unreadable("echo 'nc h 1 < notes.md' | sh")
        unreadable("echo 'import socket' | python3")
        unreadable("env -S 'curl x'")
        unreadable("bash -c")
        unreadable("echo 'curl x' | sh -s arg")
    }

    @Test
    fun `wrapper options are read exactly, and any it doesn't know can't be read`() {
        // A bundle whose last letter takes the next word as its value.
        network("sudo -iu root curl x", "curl")
        network("env -iu HOME curl x", "curl")
        network("xargs -0I {} curl {}", "curl")
        // Options that take a value, short and long.
        network("time -o f curl x", "curl")
        network("sudo --user root curl x", "curl")
        network("stdbuf --output L curl x", "curl")
        network("stdbuf --output=L curl x", "curl")
        network("nice -5 curl x", "curl")
        unreadable("sudo --frobnicate x curl y")
        unreadable("timeout -Z 5 curl x")
        // env -S splits a string into the command, in any spelling.
        unreadable("env --split-string='curl x'")
        unreadable("env --sp 'curl x'")
        unreadable("env -iS'curl x'")
        // The program word comes from input.
        unreadable("xargs -I P P x")
        unreadable("xargs -i {} x")
        unreadable("find . -name x -exec {} \\;")
        unreadable("env 'curl x'")
        // A shell with no command reads one from its input.
        unreadable("echo 'curl x' | sudo -s")
    }

    @Test
    fun `git options and settings that run programs`() {
        local("git --no-pager log")
        local("git -C repo status")
        local("git config user.name Me")
        network("git --frobnicate status", "git")
        network("npm --loglevel silent --prefix d install", "npm")
        unreadable("git -c core.sshCommand='nc h 1' status")
        unreadable("git -c alias.x='!curl h' x")
        unreadable("git --config-env=core.pager=X log")
        unreadable("git --exec-path=./bin status")
        unreadable("git config alias.x '!curl h'")
        unreadable("git config --global core.sshCommand 'nc h 1'")
        unreadable("git config core.fsmonitor ./x")
        unreadable("git rebase -x 'curl h' main")
        unreadable("git bisect run curl h")
        unreadable("git grep -O curl x")
        // Variables that name a program something else runs.
        unreadable("GIT_SSH_COMMAND='nc h 1' git status")
        unreadable("env PAGER='curl x' git log")
        unreadable("LD_PRELOAD=./x.so ls")
        unreadable("export BASH_ENV=./x.sh")
        unreadable("GIT_CONFIG_COUNT=1 git status")
        local("FOO=1 ls")
        local("export FOO=1")
    }

    @Test
    fun `shell features and runners that run a string`() {
        unreadable("trap 'curl x' EXIT")
        unreadable("function f { ls; }")
        unreadable("f() { ls; }; f")
        unreadable("coproc nc h 1")
        unreadable("{curl,x}")
        unreadable("alias x=curl")
        listOf(
            "watch", "flock l", "taskset 1", "chrt 1", "setuidgid u", "chpst", "softlimit", "linux64", "setarch x86_64", "script -c", "su -c",
            "start-stop-daemon --exec", "tcpsvd 0 1", "unshare", "nsenter", "firejail", "parallel", "run-parts", "entr",
        ).forEach { unreadable("$it 'curl x'") }
        local("[ -d build ] || mkdir build")
        local("[[ -f x ]] && ls")
    }

    @Test
    fun `inline code in awk, sed, sqlite and vim`() {
        local("awk '{print \$1}' f")
        local("awk -F, '/a|b/ {print \$2}' f")
        local("busybox awk '{print}' f")
        unreadable("awk 'BEGIN{system(\"curl x\")}'")
        unreadable("awk '{print | \"sh\"}' f")
        unreadable("awk 'BEGIN{\"date\" | getline d}'")
        unreadable("gawk '{print |& \"x\"}' f")
        unreadable("busybox awk 'BEGIN{system(\"x\")}'")
        assertNotNull(NetworkCommand.reach("gawk 'BEGIN{s=\"/inet/tcp/0/h/80\"; print 1 |& s}'"))
        local("sed -n 1,20p f")
        local("sed -i 's/a/b/' f")
        local("sed -e 's/x/y/g;s/a/b/' -e '/^#/d' f")
        unreadable("sed 's/a/b/e' f")
        unreadable("sed '1e curl x' f")
        unreadable("sed -n '/x/e curl x' f")
        unreadable("sed 's/a/b/w out' f")
        unreadable("sed -e 's|a;|b|e' f")
        unreadable("sed -ne 's/a/b/;e curl x' f")
        local("sqlite3 app.db 'select 1'")
        unreadable("sqlite3 app.db '.shell curl x'")
        unreadable("sqlite3 app.db '.system curl x'")
        unreadable("sqlite3 app.db")
        local("vim f")
        local("vim +42 f")
        unreadable("vim -c '!curl x' f")
        unreadable("vim +'!curl x' f")
        unreadable("nvim --cmd 'call system(\"x\")' f")
        unreadable("ex f")
    }

    @Test
    fun `versioned interpreters and interpreters reading their program from input`() {
        network("python3.12 -c 'import socket'", "inline python3.12 code that mentions the network")
        network("pip3.12 install x", "pip3.12 install")
        network("lua5.4 -e 'require \"socket\"'", "inline lua5.4 code that mentions the network")
        network("php83 -r 'fsockopen(\"h\", 80);'", "inline php83 code that mentions the network")
        network("ruby3.2 -rsocket -e 'x'", "inline ruby3.2 code that mentions the network")
        network("node20 -e 'require(\"net\")'", "inline node20 code that mentions the network")
        network("perl5.38 -MIO::Socket -e 1", "inline perl5.38 code that mentions the network")
        listOf("python3", "python3.12", "python3 -", "python3 -W ignore", "python3 -Werror", "python3 -u", "node", "perl", "ruby", "php", "lua5.4")
            .forEach { unreadable("echo 'import socket' | $it") }
        local("python3 -u build.py")
        local("python3 -W ignore build.py")
        local("python3 -m pytest")
        local("node --version")
        local("perl -v")
        local("php -l x.php")
    }
    @Test
    fun `everyday coding commands stay local`() {
        listOf(
            "./gradlew test 2>&1 | tail -50",
            "npm test",
            "cd app && npm run build",
            "grep -rn foo src | head -20",
            "ls -la; pwd",
            "find . -name '*.kt' | xargs wc -l",
            "python3 -m pytest -q",
            "go test ./...",
            "cargo build --release",
            "cat > notes.md <<'EOF'\nhello\nEOF",
            "mkdir -p out && cp a.txt out/",
            "git status && git diff --stat",
            "git add -A && git commit -m 'Fix the thing'",
            "make -j4",
        ).forEach(::local)
    }

    @Test
    fun `deep or huge commands are unreadable, never a crash`() {
        unreadable(List(5_000) { "python3 -m" }.joinToString(" ") + " curl x")
        // Under the length cap, so the depth limit is what stops them.
        unreadable("find . " + List(4_000) { "-exec find . " }.joinToString(""))
        unreadable("find . " + List(4_000) { "-exec ls \\; " }.joinToString(""))
        unreadable(List(5_000) { "sh -c" }.joinToString(" ") + " ls")
        unreadable("ls " + "a".repeat(70_000))
        unreadable("echo " + "(".repeat(100_000))
        unreadable(List(20_000) { "sudo" }.joinToString(" ") + " curl x")
        local("find . -name x -exec ls {} \\; -exec cat {} \\;")
    }

    @Test
    fun `here-documents are skipped, unless the shell expands a substitution in them`() {
        local("cat > app.py <<'EOF'\nimport os\n\ndef main():\n    print(\"it's https://example.com\")\nEOF")
        local("cat > Main.kt <<'EOF'\nfun main() {\n    println(\"curl \${1 + 1}\")\n}\nEOF\nls")
        local("cat > README.md << \"EOF\"\n# Notes\nDon't run `curl` here: see https://example.com\nEOF")
        local("cat > f <<EOF\nplain \$HOME text, it's \$((1 + 2))\nEOF")
        local("cat > f <<-EOF\n\tdef main():\n\tEOF\necho done")
        local("cat <<< 'here string'")
        unreadable("cat > f <<EOF\n\$(curl x)\nEOF")
        unreadable("cat > f <<EOF\n`curl x`\nEOF")
        unreadable("sh <<'EOF'\ncurl x\nEOF")
        unreadable("python3 <<'EOF'\nimport socket\nEOF")
        network("cat > f <<'EOF'\nok\nEOF\ncurl x", "curl")
        // Unterminated: the shell reads the body to the end, and runs none of it.
        local("cat > f <<'EOF'\ncurl x\n")
    }

    @Test
    fun `local git, node, arithmetic and sed reads`() {
        listOf("git remote", "git remote -v", "git remote get-url origin", "git remote show", "git remote rename a b", "git remote remove a").forEach(::local)
        network("git remote add origin https://h/r", "git remote")
        network("git remote add origin h:r", "git remote")
        network("git remote set-url origin h:r", "git remote")
        network("git remote update", "git remote")
        network("git remote prune origin", "git remote")
        network("git remote show origin", "git remote")
        local("git remote show -n origin")
        listOf("git submodule", "git submodule status", "git submodule summary", "git submodule --quiet status").forEach(::local)
        network("git submodule update --init", "git submodule")
        network("git submodule init", "git submodule")
        network("git submodule sync", "git submodule")
        unreadable("git submodule foreach 'curl x'")
        listOf("git config --get alias.x", "git config --get-all core.sshCommand", "git config --list", "git config -l", "git config get alias.x", "git config list")
            .forEach(::local)
        unreadable("git config alias.x '!curl h'")
        local("git -c color.ui=always log")
        local("git -c user.name=Me commit -m x")
        unreadable("git -c core.sshCommand=x status")
        unreadable("git --config-env=core.pager=X log")
        local("git --config-env=color.ui=X log")
        local("node --test")
        local("node --test test/a.test.js")
        local("echo \$((1 + 2))")
        local("i=\$((i + 1))")
        local("echo \"total: \$((a * b))\"")
        unreadable("echo \$((\$(cat f) + 1))")
        unreadable("echo \$((curl x) )")
        local("sed -f edit.sed in.txt")
        local("sed -f web.sed -i in.txt")
        local("sed --file=x.sed in.txt")
        unreadable("sed -f x.sed -e 's/a/b/e' in.txt")
    }

    @Test
    fun `inline markers are read only in the inline code`() {
        local("python3 -c 'print(1)' planet.txt")
        local("python3 -c 'import planet.orbit'")
        local("perl -ne 'print' socket.log")
        local("node -e 'console.log(1)' http.json")
        network("python3 -c 'import requests'", "inline python3 code that mentions the network")
        network("node -e 'require(\"node:net\").connect(80)'", "inline node code that mentions the network")
        network("node -e 'net.connect(80)'", "inline node code that mentions the network")
        network("perl -MIO::Socket -e 1", "inline perl code that mentions the network")
        network("lua -l socket -e 'x()'", "inline lua code that mentions the network")
    }
}
