#!/usr/bin/env python3
"""Check the explicit Gradle, JUnit and shell routes for tracked host checks."""

from collections import Counter
from pathlib import Path
import re
import subprocess
import sys


ROOT = Path(__file__).resolve().parent.parent
GRADLE = 'app/build.gradle'
JUNIT = 'app/src/test/java/HostRegressionTest.java'
HOST = 'tests/host-regression.sh'
SHELL_CHECKS = {
    'RawEditFullSourceTest.java': 'tests/raw-full-source.sh',
    'RawEditStateTest.java': 'tests/raw-edit-state.sh',
    'RawEditToneTest.java': 'tests/raw-edit-state.sh',
}
EXTERNAL_CHECKS = {
    'RawPreviewCorpusTest.java': 'tests/raw-corpus.sh',
    'RawPreviewTest.java': 'tests/run.sh',
}
INFRASTRUCTURE = {HOST, 'tests/ci-android-instrumentation.sh'}
GRADLE_ONLY_CHECKS = {'CameraExFatCheck', 'PhotoImportCopyCheckKt'}
NAME = r'[A-Za-z_$][\w$]*'
CLASS = rf'{NAME}(?:\.{NAME})*'
QUOTED = r'"(?:\\.|[^"\\])*"' r"|'(?:\\.|[^'\\])*'"
JAVA_TOKEN = re.compile(rf'{QUOTED}|//[^\n]*|/\*[\s\S]*?\*/')
ANNOTATION = rf'@{CLASS}(?:\([^\n]*\))?'
TEST_ANNOTATION = r'@(?:org\.junit\.jupiter\.api\.)?Test\b'
ANNOTATED_METHOD = re.compile(
    rf'(?m)^[ \t]*(?P<annotations>(?:{ANNOTATION}[ \t]*\n[ \t]*)+)'
    rf'(?:(?:public|protected)\s+)?void\s+(?P<name>{NAME})\s*\(\s*\)'
    r'\s*(?:throws\s+Exception\s*)?\{'
)
SHELL_JAVA = re.compile(
    rf'\s*java(?:\s+-D[\w.]+=\w+|\s+--add-modules\s+[\w.]+)*'
    rf'\s+-cp\s+"[^"\n]+"\s+({CLASS})(?:\s+"\$[\w@]+(?:/[\w.-]+)*")*\s*'
)


def require(condition, message):
    if not condition:
        raise ValueError(message)


def describe(values):
    return ', '.join(sorted(values))


def unique(items, route):
    repeated = [item for item, count in Counter(items).items() if count > 1]
    require(not repeated, f'{route}: duplicate registration: {describe(repeated)}')
    return set(items)


def same(actual, expected, route):
    missing = expected - actual
    unexpected = actual - expected
    problems = []
    if missing:
        problems.append(f'missing: {describe(missing)}')
    if unexpected:
        problems.append(f'unexpected: {describe(unexpected)}')
    require(not problems, f'{route}: {"; ".join(problems)}')


def read(path):
    return (ROOT / path).read_text(encoding='utf-8')


def without_comments(source):
    def mask_comment(match):
        token = match[0]
        return re.sub(r'[^\n]', ' ', token) if token.startswith('/') else token

    return JAVA_TOKEN.sub(mask_comment, source)


def find_one(pattern, source, context):
    matches = list(re.finditer(pattern, source))
    require(len(matches) == 1, f'{context}: expected one declaration, found {len(matches)}')
    return matches[0]


def gradle_sources():
    source = without_comments(read(GRADLE))
    find_one(r"(?m)^\s*def hostChecksDirectory\s*=\s*rootProject\.file\('tests'\)\s*$",
             source, f'{GRADLE} hostChecksDirectory')
    block = find_one(r'(?ms)^[ \t]*def hostJavaChecks\s*=\s*\[([^\]]*)\][ \t]*$',
                     source, f'{GRADLE} hostJavaChecks')[1]
    java_entry = rf"'({NAME}\.java)'"
    require(re.fullmatch(rf'\s*{java_entry}(?:\s*,\s*{java_entry})*\s*,?\s*', block),
            f'{GRADLE} hostJavaChecks: expected a list of literal Java file names')
    find_one(r'(?m)^\s*javaChecks\.from\(hostJavaChecks\.collect\s*\{\s*'
             r'new File\(hostChecksDirectory,\s*it\)\s*\}\)\s*$',
             source, f'{GRADLE} Java staging')
    require(len(re.findall(r'(?m)^\s*javaChecks\.from\b', source)) == 1,
            f'{GRADLE} Java staging: expected one registration from hostJavaChecks')
    kotlin = []
    for call in re.findall(r'(?m)^\s*kotlinChecks\.from\b([^\n]*)', source):
        literal = re.fullmatch(rf"\(new File\(hostChecksDirectory,\s*'({NAME}\.kt)'\)\)\s*", call)
        require(literal, f'{GRADLE} Kotlin staging: expected a literal Kotlin file name: {call}')
        kotlin.append(literal[1])
    return unique(re.findall(java_entry, block) + kotlin, f'{GRADLE} staging')


def method_body(source, start, name):
    depth = 1
    for token in re.finditer(rf'{QUOTED}|[{{}}]', source[start:]):
        if token[0] == '{':
            depth += 1
        elif token[0] == '}':
            depth -= 1
            if depth == 0:
                return source[start:start + token.start()]
    raise ValueError(f'{JUNIT} {name}: method body did not end')


def junit_routes():
    source = without_comments(read(JUNIT))
    masked = re.sub(QUOTED, lambda match: re.sub(r'[^\n]', ' ', match[0]), source)
    cls = find_one(r'(?m)^public class HostRegressionTest\s*\{', masked, JUNIT)
    require(not re.search(r'(?m)^\s*@', masked[:cls.start()]),
            f'{JUNIT}: unsupported class annotation on HostRegressionTest')
    if re.search(r'@Test\b', masked):
        require(re.search(r'(?m)^import org\.junit\.jupiter\.api\.Test;', masked),
                f'{JUNIT}: @Test must import org.junit.jupiter.api.Test')
    methods = [match for match in ANNOTATED_METHOD.finditer(source, cls.end())
               if re.search(TEST_ANNOTATION, match['annotations'])]
    require(len(methods) == len(re.findall(TEST_ANNOTATION, masked)),
            f'{JUNIT}: unsupported @Test declaration; expected a no-argument void method')
    mains = []
    scripts = []
    for method in methods:
        name = method['name']
        before = masked[cls.end():method.start()]
        require(before.count('{') == before.count('}'),
                f'{JUNIT} {name}: expected an @Test directly in HostRegressionTest')
        annotations = re.findall(rf'(?m)^\s*@({CLASS})', method['annotations'])
        annotations = {annotation.rsplit('.', 1)[-1] for annotation in annotations}
        if 'Disabled' in annotations:
            continue
        require(annotations == {'Test'}, f'{JUNIT} {name}: unsupported @Test annotations')
        body = method_body(source, method.end(), name)
        main = re.fullmatch(rf'\s*({CLASS})\.main\(\s*(?:NO_ARGS)?\s*\);\s*', body)
        if main:
            mains.append(main[1].rsplit('.', 1)[-1])
            continue
        # The RAW full-source wrapper starts the launcher and asserts its exit status.
        script = re.search(r'Path script = Path\.of\(System\.getProperty\('
                           r'"loupe\.repoRoot", "\."\), "(tests/[\w-]+\.sh)"\);', body)
        required = (
            'new ProcessBuilder("sh", script.toString())',
            'Process check = command.start();',
            'assertEquals(0, check.exitValue(),',
        )
        require(script and all(fragment in body for fragment in required),
                f'{JUNIT} {name}: expected one direct main call or the RAW shell wrapper')
        scripts.append(script[1])
    return unique(mains, f'{JUNIT} main calls'), unique(scripts, f'{JUNIT} shell calls')


def shell_mains(path):
    # Shared launchers use a direct java command with an explicit classpath.
    mains = []
    for number, line in enumerate(read(path).replace('\\\n', '').splitlines(), start=1):
        if re.match(r'\s*(?:(?:exec|command|env)\s+)?java\b', line):
            command = SHELL_JAVA.fullmatch(line)
            require(command, f'{path}:{number}: unsupported java invocation: {line.strip()}')
            mains.append(command[1].rsplit('.', 1)[-1])
    return unique(mains, f'{path} main calls')


def shell_case_paths(text, context):
    paths = r'tests/[\w-]+\.sh'
    require(re.fullmatch(rf'{paths}(?:\|{paths})*', text),
            f'{HOST} {context}: expected literal tests/*.sh paths separated by |')
    return unique(text.split('|'), f'{HOST} {context}')


def shell_routes(launchers, junit_mains, junit_scripts):
    source = read(HOST).replace('\\\n', '')
    source = re.sub(r'(?m)^[ \t]*#[^\n]*\n', '', source)
    outer = find_one(r'(?ms)^  case "\$check" in\n(.*?)^  esac$', source, f'{HOST} shell exclusions')[1]
    exclusions = re.fullmatch(
        r'\s*([^\n]+)\)\s+continue\s*;;\s*([^\n]+)\)\n'
        r'[^\n]*Requires an external RAW fixture[^\n]*\n\s*continue\s*;;\s*', outer
    )
    require(exclusions, f'{HOST} shell exclusions: expected infrastructure and external RAW cases')
    same(shell_case_paths(re.sub(r'\s+', '', exclusions[1]), 'infrastructure exclusions'),
         INFRASTRUCTURE, f'{HOST} infrastructure exclusions')
    same(shell_case_paths(re.sub(r'\s+', '', exclusions[2]), 'external RAW exclusions'),
         set(EXTERNAL_CHECKS.values()), f'{HOST} external RAW exclusions')
    combined = find_one(r'(?ms)^  if \[ "\$\{1:-\}" = --junit-in-gradle \]; then\s*'
                        r'case "\$check" in\s*(.*?)\) continue ;;\s*esac\s*fi$',
                        source, f'{HOST} combined skip')[1]
    skipped = shell_case_paths(re.sub(r'\s+', '', combined), 'combined skip')
    require(skipped <= launchers, f'{HOST} combined skip: missing tracked launchers: '
            f'{describe(skipped - launchers)}')
    dedicated_mains = set()
    for checks in (SHELL_CHECKS, EXTERNAL_CHECKS):
        for filename, launcher in checks.items():
            require(launcher in launchers, f'{launcher}: missing tracked launcher for {filename}')
            mains = shell_mains(launcher)
            same(mains, {Path(f).stem for f, path in checks.items() if path == launcher},
                 f'{launcher} main calls')
            if launcher in junit_scripts:
                dedicated_mains.update(mains)

    shared = set(junit_scripts)
    seen = set(dedicated_mains)
    for launcher in sorted(launchers - INFRASTRUCTURE - set(EXTERNAL_CHECKS.values()) - junit_scripts):
        mains = shell_mains(launcher)
        require(not mains & seen, f'{launcher}: duplicate standalone main: {describe(mains & seen)}')
        seen.update(mains)
        if launcher in skipped:
            require(mains, f'{launcher}: combined skip has no supported direct java calls')
            require(mains <= junit_mains, f'{launcher}: combined skip would omit mains missing '
                    f'from {JUNIT}: {describe(mains - junit_mains)}')
        if mains & junit_mains:
            shared.add(launcher)
    same(skipped, shared, f'{HOST} combined skip for shared launchers')
    require(GRADLE_ONLY_CHECKS <= junit_mains,
            f'{JUNIT}: missing Gradle-only mains: {describe(GRADLE_ONLY_CHECKS - junit_mains)}')
    same(seen - dedicated_mains, junit_mains - GRADLE_ONLY_CHECKS, f'{HOST} standalone main calls')
    return len(shared - junit_scripts)


def check():
    listed = subprocess.check_output(['git', 'ls-files', '-z', '--', 'tests'], cwd=ROOT)
    direct = {path for path in listed.decode('utf-8').split('\0') if path.count('/') == 1}
    jvm = {Path(path).name for path in direct if path.endswith(('.java', '.kt'))}
    launchers = {path for path in direct if path.endswith('.sh')}
    disappeared = {filename for filename in jvm if not (ROOT / 'tests' / filename).is_file()}
    require(not disappeared, f'tests/: tracked JVM checks missing on disk: {describe(disappeared)}')

    staged = gradle_sources()
    exceptions = set(SHELL_CHECKS) | set(EXTERNAL_CHECKS)
    require(not staged & exceptions, f'{GRADLE}: staged dedicated-shell or external RAW checks: '
            f'{describe(staged & exceptions)}')
    same(staged | exceptions, jvm, f'{GRADLE} and explicit launchers against tracked tests/')

    junit_mains, junit_scripts = junit_routes()
    by_main = {Path(filename).stem + ('Kt' if filename.endswith('.kt') else ''): filename
               for filename in staged}
    require(len(by_main) == len(staged), f'{GRADLE}: staged files collide on a JVM main class name')
    same({by_main.get(main, main) for main in junit_mains}, staged, f'{JUNIT} active @Test main calls')
    same(junit_scripts, set(SHELL_CHECKS.values()), f'{JUNIT} active @Test shell calls')
    shared_launchers = shell_routes(launchers, junit_mains, junit_scripts)
    java_count = sum(filename.endswith('.java') for filename in staged)
    print(f'PASS host registration: {java_count} Java and {len(staged) - java_count} Kotlin staged '
          f'and mapped to {len(junit_mains)} JUnit mains, {shared_launchers} shared main launchers, '
          f'{len(junit_scripts)} JUnit shell launcher, {len(EXTERNAL_CHECKS)} external RAW launchers')


if __name__ == '__main__':
    try:
        check()
    except (OSError, ValueError, subprocess.CalledProcessError) as error:
        print(f'FAIL host registration: {error}', file=sys.stderr)
        sys.exit(1)
