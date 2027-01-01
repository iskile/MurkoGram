#!/usr/bin/env python3
"""Keeps what the fork has changed in the files of Telegram and Nekogram from getting lost in a merge.

A merge can drop a line of the fork without a conflict and without an error of the compiler: a switched off analytics
request would be back, a menu would lose its item. Tools/fork_hooks.txt has the lines of every such change, or three of
a long one.

    python3 Tools/fork_hooks.py check              are they all still there? The build runs this before it compiles
    python3 Tools/fork_hooks.py update [COMMIT]    writes the list anew from the working tree, after a change in these
                                                   files; COMMIT is the one of Nekogram that has been merged last, only
                                                   needed after a merge: the list keeps it
"""
import collections
import os
import re
import subprocess
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
LIST = os.path.join(ROOT, 'Tools', 'fork_hooks.txt')
BASE = '# Nekogram: '
KINDS = ('.java', '.kt', '.kts', '.gradle', '.c', '.cpp', '.h', '.txt', '.properties', '.xml', '.pro')
# only the name of the app is another one there, and the translators of Nekogram change these texts all the time
SKIPPED = re.compile(r'.*/values-(?!uk/)[^/]+/strings_neko\.xml')
LONG_HUNK = 20


def git(*arguments):
    return subprocess.run(['git', '-C', ROOT, *arguments], check=True, capture_output=True, text=True).stdout


def read(path):
    """How many times each line is in the file; None if there is no such file."""
    try:
        with open(os.path.join(ROOT, path), encoding='utf-8') as file:
            return collections.Counter(line.strip() for line in file)
    except FileNotFoundError:
        return None


def is_long(line):
    return len(re.findall(r'\w', line)) >= 8


def telling(line):
    """Not a bracket, a comment, or something that the compiler would miss anyway."""
    return is_long(line) and not re.match(r'(//|/\*|\*|#(?!include|define|if)|import |<!--|package )', line)


def choose(lines, other):
    """Of one change: the lines that are not in the other version; of a long change three long ones."""
    chosen = [line for line in lines if telling(line) and line not in other]
    if len(chosen) > LONG_HUNK:
        size = len(chosen)
        return [max(chosen[i * size // 3:(i + 1) * size // 3], key=len) for i in range(3)]
    return chosen


def choose_comment(lines, other):
    """Something is switched off and only a comment tells about it: without it the line could come back in another form."""
    return [max(comments, key=len)] if (comments := [line for line in lines if is_long(line) and line not in other]) else []


def update(base):
    if subprocess.run(['git', '-C', ROOT, 'cat-file', '-e', base + '^{commit}'], capture_output=True).returncode != 0:
        sys.exit(f'The commit {base} of Nekogram is not in this clone, which is a shallow one: git fetch --unshallow origin')
    files = [name for name in git('diff', '--diff-filter=M', '--name-only', base).splitlines()
             if name.endswith(KINDS) and not SKIPPED.fullmatch(name)]
    text = [__doc__.splitlines()[0].replace('Keeps', '# Keeps'),
            '# Written by Tools/fork_hooks.py, which tells about it. "+" has to be in the file, "-" must not come back.',
            BASE + git('rev-parse', base).strip(), '']
    count = 0
    for name in files:
        before = collections.Counter(line.strip() for line in git('show', base + ':' + name).splitlines())
        after = read(name)
        added, removed, hooks = [], [], []
        # the last one ends the change before it
        for line in git('diff', '-U0', base, '--', name).splitlines()[4:] + ['@@']:
            if line.startswith('@@'):
                gone = choose(removed, after)
                hooks += ['+ ' + one for one in choose(added, before) or gone and choose_comment(added, before)] + ['- ' + one for one in gone]
                added, removed = [], []
            elif line.startswith('+'):
                added.append(line[1:].strip())
            elif line.startswith('-'):
                removed.append(line[1:].strip())
        if hooks:
            text += [name] + hooks + ['']
            count += len(hooks)
    with open(LIST, 'w', encoding='utf-8') as file:
        file.write('\n'.join(text))
    print(f'{count} lines of {len(files)} files')


def check():
    name, lines, wanted, failed = None, None, None, 0
    with open(LIST, encoding='utf-8') as file:
        hooks = file.read().splitlines()
    for hook in hooks:
        if not hook or hook.startswith('# '):
            continue
        sign, line = hook[:2], hook[2:]
        if sign not in ('+ ', '- '):
            name, lines, wanted = hook, read(hook), collections.Counter()
            if lines is None:
                failed += 1
                lines = collections.Counter()
                print(f'::error file={name}::The file is missing: where is the change of the fork now?')
            continue
        if sign == '+ ':
            wanted[line] += 1
            wrong = lines[line] < wanted[line]
        else:
            wrong = lines[line] > 0
        if wrong:
            failed += 1
            print(f'::error file={name}::{"A line of the fork is missing" if sign == "+ " else "What the fork has removed is back"}: {line}')
    if failed:
        print('Look at each one, a line can also be back in another place of the file. If all is meant: python3 Tools/fork_hooks.py update')
        sys.exit(1)
    print('The changes of the fork are in place.')


def main():
    command = sys.argv[1] if len(sys.argv) > 1 else ''
    if command == 'check':
        check()
    elif command == 'update':
        base = sys.argv[2] if len(sys.argv) > 2 else None
        if base is None:
            with open(LIST, encoding='utf-8') as file:
                base = next(line[len(BASE):].strip() for line in file if line.startswith(BASE))
        update(base)
    else:
        sys.exit(__doc__)


if __name__ == '__main__':
    main()
