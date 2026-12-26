"""Host integration tests: python3 src/test/clone_profile.py (Linux, no root)."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


SCRIPT = Path(__file__).parents[1] / 'main/assets/files/plugin/clone.internal_sh'
PKG = 'org.example.app'
PATHS = ['user/{}', 'user_de/{}', 'media/{}/Android/data', 'media/{}/Android/obb', 'media/{}/Android/media']


class CloneTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        build = tempfile.TemporaryDirectory(dir=Path.cwd())
        cls.addClassCleanup(build.cleanup)
        cls.helper = str(Path(build.name) / 'nbclone')
        subprocess.run(['cc', '-O2', '-Wall', '-Wextra', '-Werror',
                        str(SCRIPT.parents[3] / 'c/clone.c'), '-o', cls.helper], check=True)

    def setUp(self):
        # Use the OS temporary filesystem: FUSE workspace mounts may lack
        # renameat2(RENAME_NOREPLACE), which the production helper requires.
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.mock('pm', '''
case "$1" in
  list)
    if [ "$3" = -U ]; then
      echo "package:org.example.app uid:$((100000 * $5 + 10123))"
      printf 'package:org.example.api%suid:%s\\n' "${PEER_SEP:- }" "$((100000 * $5 + 10123))"
      if [ -z "$FULL_GROUP" ]; then echo "package:org.example.api.debug uid:$((100000 * $5 + 10123))"; fi
      echo "package:org.example.changed uid:$((100000 * $5 + 10456))"
      if [ -n "$PEER_PM_FAIL" ]; then exit 1; fi
      exit 0
    fi
    if [ -n "$LIST_FAILED" ]; then exit 1; fi
    echo package:org.example.app.debug
    if [ "$4" != "${MISSING_USER:-10}" ] || [ -e installed ] || [ -n "$PATH_FAILED" ]; then
        echo package:org.example.app
    fi ;;
  path)
    if [ "$3" = "${MISSING_USER:-10}" ] && [ ! -e installed ]; then
        if [ -n "$RACE" ]; then touch installed; fi
        exit "${ABSENT_STATUS:-1}"
    fi
    echo package:/base.apk
    if [ "$3" != 10 ] || [ -z "$MISMATCH" ]; then echo package:/split.apk; fi
    if [ -f pm_error ]; then exit 1; fi ;;
  install-existing) touch installed ;;
  *) exit 1 ;;
esac''')
        self.mock('am', '''
case "$1" in
  get-started-user-state) echo "${STATE:-RUNNING_UNLOCKED}"
      if [ -n "$STATE_ERROR" ]; then exit 1; fi ;;
  force-stop)
    if [ "$4" = org.example.api ] && [ "$3" = "$ACTIVE_PLUGIN_USER" ]; then
      if [ -n "$IGNORE_FIRST" ] && [ ! -e first_stop ]; then touch first_stop; exit 0; fi
      if [ -n "$SURVIVOR" ]; then exit 0; fi
      rm -rf proc/424242
    fi ;;
  *) exit 1 ;;
esac''')
        self.mock('ls', 'echo "u:object_r:app_data_file:s0:c123,c456 $2"')
        self.mock('chcon', ':')
        self.mock('restorecon', ':')
        self.mock('mkdir', '''
if [ -e space_exhausted ]; then exit 1; fi
exec /bin/mkdir "$@"''')
        self.mock('box', '''case "$1" in
  ls) if [ -n "$LIST_ERROR" ] && [ "$2" = -A1 ]; then exit 1; fi
      if [ -z "$TOYBOX" ]; then shift; exec /bin/ls "$@"; fi ;;
  stat)
    if [ "$2" = -f ] && [ -n "$BLOCK_ERROR" ]; then exit 1; fi
    case "$2:$3:$4" in
      -c:%u:*/10/org.example.app) echo 1010123; exit ;;
      -c:%u:*/0/org.example.app) echo 10123; exit ;;
      -c:%s:*) echo "${APK_SIZE:-1024}"; exit ;;
    esac ;;
  find)
    if [ -n "$INSTALL_ON_WALK" ]; then touch installed; fi
    if [ "$3" = -exec ] && [ -z "$REAL_SIZE" ]; then
        echo "${ENTRY_BYTES:-4096} ${BLOCKS:-8}"
        if [ -n "$FIND_FAILS" ]; then exit 1; fi
        exit 0
    fi ;;
  df) exit 1 ;;
  chown) exit 0 ;;
  move)
      if [ -n "$UPDATE_DURING_MOVE" ]; then touch pm_error; fi
      case "$2" in
        */user_de/10/*/new/.hidden*)
          if [ -n "$RESET_BEFORE_ROLLBACK" ] && [ ! -e injected ]; then
              dst=data/media/10/Android/obb/org.example.app
              mv "$dst" before-reset && mkdir "$dst" && echo reset > "$dst/.hidden file" && touch injected
              exit 1
          fi ;;
        */user/10/org.example.app/stale)
          if [ -n "$RESET_AT_MOVE" ] && [ ! -e injected ]; then
              mv "${2%/*}" before-reset && mkdir "${2%/*}" && echo reset > "$2" && touch injected
          fi ;;
      esac
      if [ -n "$RESET_LATER_ROOT" ] && [ ! -e injected ]; then
          dst=data/user/10/org.example.app
          mv "$dst" before-reset && mkdir "$dst" && echo reset > "$dst/new-user-data" && touch injected
      fi
      if [ -n "$LOSE_STAGE" ] && [ ! -e injected ]; then
          mv data/user/10/.nb-clone.*/new missing-stage && touch injected
      fi
      case "$2" in
        */user/10/*/new/.hidden*) if [ -n "$COLLISION" ]; then
            dest=$3
            if [ -d "$dest" ]; then dest=$dest/${2##*/}; fi
            case "$COLLISION" in
              link) ln -s not-found "$dest" ;;
              open) printf late > "$HOLD/late" ;;
              extra) printf late > "${dest%/*}/unrelated" ;;
              absent) mkdir -p data/media/10/Android/obb/org.example.app &&
                      printf late > data/media/10/Android/obb/org.example.app/late ;;
              *) echo late > "$dest" ;;
            esac && touch injected
        fi ;;
      esac
      if [ -n "$LATE_DATA" ] && [ "${2%/cache}" != "$2" ]; then
        touch "$2/late"
      fi
      case "$2" in
        */user_de/10/*/old/stale)
            # External trees have already been retracted and checked.
            if [ -n "$LATE_ROLLBACK" ]; then
                for dir in data/media/10/Android/*/.nb-clone.*/new/dir; do
                    printf late > "$dir/late" || exit 1
                done
                touch injected
            fi ;;
        */user_de/*/new/*)
            if [ -n "$NESTED_WRITE" ]; then
                f=data/media/10/Android/obb/org.example.app
                case "$NESTED_WRITE" in
                    rename) mv "$f/.hidden file" "$f/renamed" ;;
                    edit) cp -p "$f/note" snapshot && printf late > "$f/note" && touch -r snapshot "$f/note" ;;
                    *) echo late > "$f/dir/late" ;;
                esac && touch injected
                exit 1
            fi
            if [ -n "$MOVE_ERROR" ]; then touch space_exhausted; exit 1; fi ;;
      esac
      exec "$NATIVE" "$@" ;;
  prune)
      if [ -n "$SWAP_WORK" ] && [ ! -e injected ]; then
          mv "$2" "$2.original" && cp -a "$2.original" "$2" && touch injected
      fi
      exec "$NATIVE" "$@" ;;
  stop-peer)
      # Never pass synthetic PIDs to a real signal syscall.
      if [ "$SURVIVOR" = stop ] && [ "$2" = 424242 ] && [ "$3" = "$PLUGIN_UID" ] &&
         [ "$4" = "${SURVIVOR_PACKAGE:-org.example.api}" ]; then rm -rf proc/424242; exit 0; fi
      exit 1 ;;
  prepare|digest) exec "$NATIVE" "$@" ;;
  rm) if [ -n "$CLEANUP_ERROR" ]; then touch injected; exit 1; fi
      if [ -n "$LATE_CLEANUP" ] && [ ! -f injected ]; then
          printf late > "$LATE_CLEANUP/late" && touch injected
      fi ;;
  sha256sum) if [ -n "$HASH_ERROR" ]; then cat >/dev/null; printf '%064d  -\\n' 0; exit 1; fi ;;
  cp)
    if [ -n "$PM_ERROR_AFTER_COPY" ]; then touch pm_error; fi
    if [ -n "$SOURCE_CHANGE" ]; then
        case "$3" in */user_de/0/org.example.app)
            printf after > data/user/0/org.example.app/state &&
            printf after > data/user_de/0/org.example.app/state && touch injected ;; esac
    fi
    if [ -n "$RESTART" ]; then
        /bin/mkdir -p proc/424242
        echo "Uid: $FAKE_UID $FAKE_UID $FAKE_UID $FAKE_UID" > proc/424242/status
    fi
    if [ -n "$NO_SPACE" ] && [ "${3#*/obb/}" != "$3" ]; then exit 1; fi
    if [ -n "$RECREATE" ] && [ "${3#*/obb/}" != "$3" ]; then
      dst=data/user/10/org.example.app
      # Some host mounts synthesize inode numbers from the pathname. Also
      # change mode so the replacement is distinguishable on those hosts.
      mv "$dst" "$dst.previous" && mkdir -m 0711 "$dst" && touch "$dst/recreated"
    fi ;;
  sleep)
    if [ -n "$STILL_RUNNING" ] && [ -e proc/424242/status ]; then
      if [ "$STILL_RUNNING" = always ]; then
        : # destination refuses to die
      else
        echo x >> proc/424242/hits
        if [ "$(cat proc/424242/hits | wc -l)" -ge 2 ]; then rm -rf proc/424242; fi
      fi
    fi
    exit 0 ;;
esac
if [ -n "$TOYBOX" ]; then exec "$TOYBOX" "$@"; fi
exec "$@"''')
        (self.root / 'proc/1').mkdir(parents=True)
        (self.root / 'proc/1/status').write_text('Uid: 0 0 0 0\n')
        for tree in PATHS:
            src, dst = self.pair(tree)
            src.mkdir(parents=True)
            dst.mkdir(parents=True)
            (src / '.hidden file').write_text(tree)
            (dst / 'stale').write_text('old')

    def mock(self, name, body):
        file = self.root / name
        file.write_text('#!/bin/sh\necho "${0##*/} $*" >> calls\n' + body + '\n')
        file.chmod(0o755)

    def pair(self, tree):
        return tuple(self.root / 'data' / tree.format(user) / PKG for user in [0, 10])

    def assert_recovery(self, result, exposed=()):
        self.assertNotEqual(result.returncode, 0)
        retained = list(self.root.rglob('.nb-clone.*'))
        self.assertCountEqual([work.parent for work in retained],
                              [self.pair(tree)[1].parent for tree in exposed], result.stderr)
        self.assertCountEqual([line for line in result.stdout.splitlines() if line.startswith('NB_RECOVERY ')],
                              [f'NB_RECOVERY {work}' for work in retained])
        for tree in exposed:
            dst = self.pair(tree)[1]
            kept, = dst.parent.glob('.nb-clone.*/new/.hidden file')
            self.assertEqual(kept.read_text(), tree)
            if tree != PATHS[0]:  # CE may contain the concurrent writer's collision.
                self.assertFalse((dst / '.hidden file').exists())

    def clone(self, target='10', source='0', mode=None, peers=(), **env):
        self.assertTrue(SCRIPT.exists(), 'Missing clone entry point')
        # Only the sandbox copy may use an alternate data root.
        script = SCRIPT.read_text().replace('base=/data\n', 'base=$PWD/data\n')
        self.assertIn('base=$PWD/data\n', script)
        # Only the sandbox copy may inspect a fake process table.
        script = script.replace('proc_root=/proc\n', 'proc_root=$PWD/proc\n')
        self.assertIn('proc_root=$PWD/proc\n', script)
        if env.pop('INTERRUPT', False):
            move = '"$helper" move "$1" "$2" "$guard" "$key"'
            self.assertEqual(script.count(move), 1)
            script = script.replace(move, move + ' && kill -KILL "$$"')
        if mode is None:
            missing = target == env.get('MISSING_USER', '10') and not (self.root / 'installed').exists()
            mode = '--install' if missing else '--replace'
        fake_uid = int(target) * 100000 + 10123 if target.isdigit() else 1010123
        # Seed the fake process table before the script starts when the test asks for it.
        if env.get('STILL_RUNNING'):
            self.fake_proc(str(fake_uid))
        return subprocess.run([os.getenv('CLONE_SHELL', 'sh'), '-c', script, 'clone', '--v8', 'box', mode, PKG, source, target, '10123', 'box', *peers],
                              cwd=self.root,
                              env=dict(os.environ, PATH=f'{self.root}:/usr/bin:/bin',
                                       NATIVE=self.helper, FAKE_UID=str(fake_uid), **{k: str(v) for k, v in env.items()}),
                              capture_output=True, text=True)

    def fake_proc(self, uid):
        (self.root / 'proc' / '424242').mkdir(parents=True, exist_ok=True)
        (self.root / 'proc' / '424242' / 'status').write_text(
            f'Name:\tfakeapp\nState:\tS (sleeping)\nUid:\t{uid}\t{uid}\t{uid}\t{uid}\n')
        (self.root / 'proc' / '424242' / 'hits').touch()

    def test_rollback_does_not_pull_entries_out_of_a_recreated_directory(self):
        (self.root / 'installed').touch()
        result = self.clone(RESET_BEFORE_ROLLBACK=1)
        self.assertTrue((self.root / 'injected').exists(), result.stderr)
        self.assertNotEqual(result.returncode, 0)
        dst = self.pair(PATHS[3])[1]
        self.assertEqual((dst / '.hidden file').read_text(), 'reset\n')
        self.assertFalse((dst / 'stale').exists())
        old, = dst.parent.glob('.nb-clone.*/old/stale')
        self.assertEqual(old.read_text(), 'old')
        self.assertIn(f'NB_RECOVERY {old.parents[1]}', result.stdout)

    def test_recovery_paths_are_announced_before_the_first_move(self):
        (self.root / 'installed').touch()
        result = self.clone(INTERRUPT=1)
        self.assertEqual(result.returncode, -9, result.stderr)
        work, = self.pair(PATHS[4])[1].parent.glob('.nb-clone.*')
        self.assertEqual((work / 'old/stale').read_text(), 'old')
        self.assertIn(f'NB_PENDING {work}', result.stdout)
        self.assertNotIn('NB_FINISHED', result.stdout)

    def test_missing_staged_ce_tree_never_becomes_a_removal(self):
        (self.root / 'installed').touch()
        result = self.clone(LOSE_STAGE=1)
        self.assertTrue((self.root / 'injected').exists(), result.stderr)
        self.assertNotIn('NB_COMMITTED', result.stdout)
        self.assertNotEqual(result.returncode, 0)
        for tree in PATHS:
            self.assertEqual((self.pair(tree)[1] / 'stale').read_text(), 'old')

    def test_destination_reset_while_publishing_other_tree(self):
        (self.root / 'installed').touch()
        result = self.clone(RESET_LATER_ROOT=1)
        self.assertTrue((self.root / 'injected').exists(), result.stderr)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual((self.pair(PATHS[0])[1] / 'new-user-data').read_text(), 'reset\n')
        for tree in PATHS[1:]:
            self.assertEqual((self.pair(tree)[1] / 'stale').read_text(), 'old')

    def test_reset_after_shell_check_cannot_displace_new_entries(self):
        (self.root / 'installed').touch()
        result = self.clone(RESET_AT_MOVE=1)
        self.assertTrue((self.root / 'injected').exists(), result.stderr)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual((self.pair(PATHS[0])[1] / 'stale').read_text(), 'reset\n')
        self.assertEqual((self.root / 'before-reset/stale').read_text(), 'old')

    def test_failed_state_query_with_valid_stdout_blocks_preview(self):
        result = self.clone(mode='--preview', STATE_ERROR=1)
        self.assertNotEqual(result.returncode, 0)

    def test_failed_pm_query_with_matching_paths_blocks_publication(self):
        (self.root / 'installed').touch()
        result = self.clone(PM_ERROR_AFTER_COPY=1)
        self.assertNotEqual(result.returncode, 0)
        self.assertNotIn('box move', (self.root / 'calls').read_text())

    def test_package_must_still_be_verifiable_at_commit(self):
        (self.root / 'installed').touch()
        result = self.clone(UPDATE_DURING_MOVE=1)
        self.assertTrue((self.root / 'pm_error').exists())
        self.assertNotIn('NB_COMMITTED', result.stdout)
        self.assertNotEqual(result.returncode, 0)
        for tree in PATHS:
            self.assertEqual((self.pair(tree)[1] / 'stale').read_text(), 'old')

    def test_source_changed_between_copies(self):
        (self.root / 'installed').touch()
        for tree in PATHS[:2]:
            (self.pair(tree)[0] / 'state').write_text('before')
        result = self.clone(SOURCE_CHANGE=1)
        self.assertTrue((self.root / 'injected').exists(), result.stderr)
        self.assertNotEqual(result.returncode, 0)
        for tree in PATHS:
            self.assertTrue((self.pair(tree)[1] / 'stale').is_file())

    def test_install_keeps_dangling_link(self):
        self.fresh()
        result = self.clone(COLLISION='link')
        self.assertTrue((self.root / 'injected').exists(), result.stderr)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(os.readlink(self.pair(PATHS[0])[1] / '.hidden file'), 'not-found')

    def test_install_keeps_late_write_via_open_directory(self):
        self.fresh()
        cache = self.pair(PATHS[0])[1] / 'cache'
        fd = os.open(cache, os.O_RDONLY | os.O_DIRECTORY)
        self.addCleanup(os.close, fd)
        result = self.clone(COLLISION='open', HOLD=f'/proc/{os.getpid()}/fd/{fd}')
        self.assertTrue((self.root / 'injected').exists(), result.stderr)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual((cache / 'late').read_bytes(), b'late')

    def test_no_silent_merge(self):
        self.fresh()
        result = self.clone(COLLISION='extra')
        self.assertTrue((self.root / 'injected').exists(), result.stderr)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual((self.pair(PATHS[0])[1] / 'unrelated').read_text(), 'late')

    def test_previously_absent_tree_appears_during_publication(self):
        self.fresh()
        src, dst = self.pair(PATHS[3])
        shutil.rmtree(src)
        shutil.rmtree(dst)
        result = self.clone(COLLISION='absent')
        self.assertTrue((self.root / 'injected').exists(), result.stderr)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual((dst / 'late').read_text(), 'late')

    def test_install_write_after_verification_survives_cleanup(self):
        self.fresh()
        cache = self.pair(PATHS[0])[1] / 'cache'
        fd = os.open(cache, os.O_RDONLY | os.O_DIRECTORY)
        self.addCleanup(os.close, fd)
        result = self.clone(LATE_CLEANUP=f'/proc/{os.getpid()}/fd/{fd}')
        self.assertTrue((self.root / 'injected').exists(), result.stderr)
        self.assertEqual(result.returncode, 0, result.stderr)
        kept, = cache.parent.parent.glob('.nb-clone.*/old/cache/late')
        self.assertIn(f'NB_CLEANUP {kept.parents[2]}', result.stdout)
        self.assertEqual(kept.read_text(), 'late')

    def test_failed_hash_with_output_never_authorizes_a_move(self):
        (self.root / 'installed').touch()
        result = self.clone(HASH_ERROR=1)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('Cannot verify source', result.stderr)
        self.assertNotIn('box move', (self.root / 'calls').read_text())

    def test_rollback_keeps_renamed_file_in_new_root(self):
        (self.root / 'installed').touch()
        _, dst = self.pair(PATHS[3])
        shutil.rmtree(dst)
        result = self.clone(NESTED_WRITE='rename')
        self.assertTrue((self.root / 'injected').exists(), result.stderr)
        self.assertNotEqual(result.returncode, 0)
        kept, = dst.parent.glob('.nb-clone.*/new/renamed')
        self.assertEqual(kept.read_text(), PATHS[3])
        self.assertIn(f'Retracted tree changed or cannot be verified: {kept.parent}', result.stderr)
        self.assertIn(f'NB_RECOVERY {kept.parents[1]}', result.stdout)

    def test_rollback_keeps_modified_bytes_despite_preserved_time(self):
        (self.root / 'installed').touch()
        src, dst = self.pair(PATHS[3])
        (src / 'note').write_text('good')
        result = self.clone(NESTED_WRITE='edit')
        self.assertTrue((self.root / 'injected').exists(), result.stderr)
        self.assertNotEqual(result.returncode, 0)
        kept, = dst.parent.glob('.nb-clone.*/new/note')
        self.assertEqual(kept.read_text(), 'late')
        self.assertIn(f'Retracted tree changed or cannot be verified: {kept.parent}', result.stderr)
        self.assertIn(f'NB_RECOVERY {kept.parents[1]}', result.stdout)
        self.assertEqual((dst / 'stale').read_text(), 'old')

    def test_commit_survives_cleanup_failure(self):
        (self.root / 'installed').touch()
        result = self.clone(CLEANUP_ERROR=1)
        self.assertTrue((self.root / 'injected').exists(), result.stderr)
        for tree in PATHS:
            self.assertTrue((self.pair(tree)[1] / '.hidden file').exists())
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn('NB_COMMITTED', result.stdout)
        self.assertIn('NB_CLEANUP ', result.stdout)

    def test_verified_clone_discards_only_its_own_work(self):
        (self.root / 'installed').touch()
        outside = self.pair(PATHS[0])[1].parent / '.nb-clone.12345678'
        outside.mkdir()
        (outside / 'unrelated').write_text('keep')
        (self.pair(PATHS[0])[1] / 'link').symlink_to(outside)
        shutil.rmtree(self.pair(PATHS[4])[0])  # displace a whole external tree
        for _ in range(2):
            result = self.clone()
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertIn('NB_COMMITTED', result.stdout)
            self.assertEqual(result.stdout.splitlines()[-1], 'NB_FINISHED')
            self.assertNotIn('NB_BACKUP', result.stdout)
            self.assertNotIn('NB_CLEANUP', result.stdout)
            self.assertEqual((outside / 'unrelated').read_text(), 'keep')
            self.assertEqual(list(self.root.rglob('.nb-clone.*')), [outside])
            self.assertFalse(self.pair(PATHS[4])[1].exists())
            for tree in PATHS[:4]:
                self.assertEqual((self.pair(tree)[1] / '.hidden file').read_text(), tree)

    def test_cleanup_checks_work_identity_even_when_contents_match(self):
        (self.root / 'installed').touch()
        result = self.clone(SWAP_WORK=1)
        self.assertTrue((self.root / 'injected').exists(), result.stderr)
        self.assertEqual(result.returncode, 0, result.stderr)
        dst = self.pair(PATHS[4])[1]
        work, = [p for p in dst.parent.glob('.nb-clone.*') if not p.name.endswith('.original')]
        self.assertIn(f'NB_CLEANUP {work}', result.stdout)
        self.assertEqual((work / 'old/stale').read_text(), 'old')

    def test_prune_preserves_swap_after_last_file_check(self):
        (self.root / 'installed').touch()
        dst = self.pair(PATHS[0])[1]
        nested = dst / 'files'
        nested.mkdir()
        (nested / 'victim').write_bytes(b'old!')
        replacement = self.root / 'replacement'
        replacement.write_bytes(b'late')
        shutil.copystat(nested / 'victim', replacement)
        fd = os.open(nested, os.O_RDONLY | os.O_DIRECTORY)
        self.addCleanup(os.close, fd)

        # In this host copy only, swap via the previously exposed directory fd
        # just as prune acts on the checked name (direct unlink or quarantine).
        hook = '''
static void swap_before_action(const char *name) {
    if (!strcmp(name, "victim")) require(rename("replacement", getenv("VICTIM")) == 0);
}
#define unlinkat(dir, name, flags) (swap_before_action(name), unlinkat(dir, name, flags))
#define syscall(n, dir, name, ...) (swap_before_action(name), syscall(n, dir, name, __VA_ARGS__))
'''
        source = (SCRIPT.parents[3] / 'c/clone.c').read_text()
        self.helper += '-swap'
        subprocess.run(['cc', '-O2', '-Wall', '-Wextra', '-Werror', '-x', 'c', '-', '-o', self.helper],
                       input=source.replace('static void prune(', hook + 'static void prune(')
                                   .replace('static int digest(', '#undef syscall\n#undef unlinkat\nstatic int digest('),
                       text=True, check=True)
        result = self.clone(VICTIM=f'/proc/{os.getpid()}/fd/{fd}/victim')
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertFalse(replacement.exists(), 'swap did not run')
        retained = [p for p in dst.parent.glob('.nb-clone.*/**/*') if p.is_file() and p.read_bytes() == b'late']
        self.assertEqual(len(retained), 1, result.stdout)
        work, = dst.parent.glob('.nb-clone.*')
        self.assertIn(f'NB_CLEANUP {work}', result.stdout)

    def project_destination(self):
        # Use real kernel enforcement. Run with CLONE_TEST_PROJECTS=1 and
        # TMPDIR on a disposable ext4 or F2FS filesystem with project quotas.
        if not os.getenv('CLONE_TEST_PROJECTS'):
            self.skipTest('requires TMPDIR with project quotas')
        (self.root / 'installed').touch()
        src, dst = self.pair(PATHS[2])
        (dst / 'stale').unlink()
        subprocess.run(['chattr', '-p', '1040123', '+P', dst], check=True)
        (dst / 'stale').write_text('old')
        return src, dst

    def test_project_rollback_after_later_failure(self):
        src, dst = self.project_destination()
        before = (dst / 'stale').stat().st_ino
        result = self.clone(MOVE_ERROR=1)
        self.assert_recovery(result)
        self.assertIn(str(self.pair(PATHS[1])[1]), result.stderr)
        self.assertEqual((dst / 'stale').stat().st_ino, before)
        self.assertEqual((dst / 'stale').read_text(), 'old')
        self.assertFalse((dst / '.hidden file').exists())
        self.assertEqual((src / '.hidden file').read_text(), PATHS[2])

    def test_different_cache_project_is_not_stranded_on_rollback(self):
        _, dst = self.project_destination()
        cache = dst / 'cache'
        cache.mkdir()
        subprocess.run(['chattr', '-p', '1060123', '+P', cache], check=True)
        (cache / 'keep').write_bytes(b'old')
        result = self.clone(MOVE_ERROR=1)
        self.assert_recovery(result)
        self.assertEqual((cache / 'keep').read_bytes(), b'old')
        self.assertEqual((dst / 'stale').read_text(), 'old')

    def test_project_inheriting_destination(self):
        src, dst = self.project_destination()
        original = dst.stat().st_ino
        (src / 'files').mkdir()
        (src / 'files/state').write_bytes(b'new')
        result = self.clone()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn('NB_COMMITTED', result.stdout)
        self.assertEqual(dst.stat().st_ino, original)
        self.assertFalse((dst / 'stale').exists())
        for name in ['.hidden file', 'files', 'files/state']:
            attrs = subprocess.check_output(['lsattr', '-pd', dst / name], text=True)
            self.assertEqual(attrs.split()[0], '1040123')
        self.assertEqual((dst / 'files/state').read_bytes(), b'new')
        self.assertEqual((src / 'files/state').read_bytes(), b'new')
        self.assertFalse(list(self.root.rglob('.nb-clone.*')))

    def test_replacement_cleans_up_hard_links(self):
        (self.root / 'installed').touch()
        dst = self.pair(PATHS[1])[1]
        (dst / 'nested').mkdir()
        os.link(dst / 'stale', dst / 'nested/alias')
        result = self.clone()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertNotIn('NB_CLEANUP', result.stdout)
        self.assertFalse(list(self.root.rglob('.nb-clone.*')))

    def test_replacement_cleanup_refuses_late_changes(self):
        (self.root / 'installed').touch()
        dst = self.pair(PATHS[0])[1]
        (dst / 'files').mkdir()
        fd = os.open(dst / 'files', os.O_RDONLY | os.O_DIRECTORY)
        self.addCleanup(os.close, fd)
        result = self.clone(LATE_CLEANUP=f'/proc/{os.getpid()}/fd/{fd}')
        self.assertEqual(result.returncode, 0, result.stderr)
        kept, = dst.parent.glob('.nb-clone.*/old/files/late')
        self.assertEqual(kept.read_text(), 'late')
        self.assertIn(f'NB_CLEANUP {kept.parents[2]}', result.stdout)
        self.assertEqual(list(self.root.rglob('.nb-clone.*')), [kept.parents[2]])

    def test_no_free_space_probe_for_preview_install_or_replace(self):
        self.fresh()
        for mode in ('--preview', '--recheck', '--install', '--replace'):
            result = self.clone(mode=mode)
            self.assertEqual(result.returncode, 0, result.stderr)
        self.assertNotIn('box df ', (self.root / 'calls').read_text())

    def test_unavailable_estimate_does_not_block_install(self):
        self.fresh()
        preview = self.clone(mode='--preview', FIND_FAILS=1)
        self.assertEqual(preview.returncode, 0, preview.stderr)
        self.assertEqual(preview.stdout.split(), ['install', '-'])
        result = self.clone(FIND_FAILS=1)
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_preview_is_read_only_and_distinguishes_install_from_replace(self):
        for expected in ('install', 'replace'):
            if expected == 'replace':
                (self.root / 'installed').touch()
            result = self.clone(mode='--preview')
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(result.stdout.split(), [expected, '20'])
            calls = (self.root / 'calls').read_text()
            for command in ('install-existing', 'force-stop', 'mktemp', 'box cp', 'box move'):
                self.assertNotIn(command, calls)
            self.assertEqual((self.pair(PATHS[0])[1] / 'stale').read_text(), 'old')

    def test_stale_confirmation_cannot_change_operation(self):
        for confirmed in ('--replace', '--install'):
            if confirmed == '--install':
                (self.root / 'installed').touch()
            result = self.clone(mode=confirmed)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn('Destination changed', result.stderr)
            calls = (self.root / 'calls').read_text()
            self.assertNotIn('install-existing', calls)
            self.assertNotIn('force-stop', calls)

    def fresh(self, target=1):
        for tree in PATHS:
            dst = self.pair(tree)[target]
            for entry in dst.iterdir():
                entry.unlink()
        (self.pair(PATHS[0])[target] / 'cache').mkdir()

    def test_owner_alias_must_resolve_to_data_data(self):
        owner = self.root / 'data/user/0'
        alias = self.root / 'data/data'
        owner.rename(alias)
        owner.symlink_to('../data')
        result = self.clone(mode='--preview')
        self.assertEqual(result.returncode, 0, result.stderr)
        owner.unlink()
        owner.symlink_to('10')
        self.assertNotEqual(self.clone(mode='--preview').returncode, 0)

    def test_preview_refreshes_operation_after_walk(self):
        result = self.clone(mode='--preview', INSTALL_ON_WALK=1)
        self.assertEqual(result.stdout.split(), ['replace', '20'])

    def test_unreadable_pid_still_listed_is_not_dead(self):
        (self.root / 'installed').touch()
        (self.root / 'proc/9000').symlink_to('missing')
        self.assertNotEqual(self.clone().returncode, 0)
        self.assertNotIn('box cp', (self.root / 'calls').read_text())

    def test_single_thread_zombie_is_not_a_writer(self):
        (self.root / 'installed').touch()
        for pid, uid in [(401, 10123), (402, 1010123)]:
            task = self.root / f'proc/{pid}'
            task.mkdir()
            (task / 'status').write_text(f'Name:\tbash\nState:\tZ (zombie)\n'
                f'Uid:\t{uid} {uid} {uid} {uid}\nGid:\t0 0 0 0\nThreads:\t1\n')
        result = self.clone()
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_exited_leader_with_possible_workers_is_not_safe(self):
        (self.root / 'installed').touch()
        self.fake_proc(10123)
        for thread_line in ('Threads: 2', '', 'Threads: invalid'):
            (self.root / 'proc/424242/status').write_text(
                'Name:\tworker\nState:\tZ (zombie)\nUid:\t10123 10123 10123 10123\n' + thread_line + '\n')
            result = self.clone()
            self.assertNotEqual(result.returncode, 0)
            self.assertIn('PID 424242', result.stderr)
        self.assertNotIn('box cp', (self.root / 'calls').read_text())

    def test_source_must_also_be_stopped(self):
        (self.root / 'installed').touch()
        self.fake_proc('10123')
        result = self.clone()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('Source app', result.stderr)
        self.assertIn('UID 10123', result.stderr)
        self.assertIn('fakeapp (PID 424242)', result.stderr)
        self.assertNotIn('box cp', (self.root / 'calls').read_text())

    def test_stop_confirmed_uid_peers_before_copy(self):
        (self.root / 'installed').touch()
        for profile in (0, 10):
            self.fake_proc(profile * 100000 + 10123)
            result = self.clone(peers=['org.example.api', 'org.example.changed', 'org.example.ap'],
                                ACTIVE_PLUGIN_USER=profile)
            self.assertEqual(result.returncode, 0, result.stderr)
            calls = (self.root / 'calls').read_text()
            self.assertLess(calls.index(f'am force-stop --user {profile} org.example.api\n'), calls.index('box cp'))
            self.assertNotIn(f'am force-stop --user {profile} org.example.changed', calls)
            self.assertNotIn(f'am force-stop --user {profile} org.example.ap\n', calls)
            self.assertNotIn('org.example.api.debug', calls)
            (self.root / 'calls').unlink()

    def test_native_stop_only_exact_peer_process_and_profile(self):
        if os.getuid() != 0:
            self.skipTest('Needs disposable Android-range user IDs')
        with subprocess.Popen(['com.termux.api', '30'], executable='/bin/sleep',
                              user=10642, group=10642, extra_groups=[]) as child:
            try:
                def stop(uid, name):
                    return subprocess.run([self.helper, 'stop-peer', str(child.pid), str(uid), name]).returncode

                for uid, name in ((1010642, 'com.termux.api'), (10642, 'com.termux'),
                                  (10642, 'com.termux.api.debug'), (0, 'com.termux.api')):
                    self.assertNotEqual(stop(uid, name), 0)
                    self.assertIsNone(child.poll())
                self.assertEqual(stop(10642, 'com.termux.api'), 0)
                self.assertLess(child.wait(timeout=2), 0)
            finally:
                if child.poll() is None:
                    child.terminate()

    def test_retry_live_peer_when_first_stop_does_not_work(self):
        (self.root / 'installed').touch()
        self.fake_proc(10123)
        result = self.clone(peers=['org.example.api'], ACTIVE_PLUGIN_USER=0, IGNORE_FIRST=1)
        self.assertEqual(result.returncode, 0, result.stderr)
        calls = (self.root / 'calls').read_text().split('box cp')[0]
        self.assertGreaterEqual(calls.count('am force-stop --user 0 org.example.api\n'), 2)
        self.assertNotIn('box stop-peer', calls)

    def test_peer_spacing_matches_app_inventory(self):
        (self.root / 'installed').touch()
        self.fake_proc(10123)
        result = self.clone(peers=['org.example.api'], ACTIVE_PLUGIN_USER=0, PEER_SEP='  \t')
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_persistent_peer_in_fully_selected_uid_group(self):
        (self.root / 'installed').touch()
        for profile in (0, 10):
            uid = profile * 100000 + 10123
            self.fake_proc(uid)
            result = self.clone(peers=['org.example.api'], ACTIVE_PLUGIN_USER=profile,
                                SURVIVOR='stop', FULL_GROUP=1, PLUGIN_UID=uid)
            self.assertEqual(result.returncode, 0, result.stderr)
            calls = (self.root / 'calls').read_text().split('box cp')[0]
            before = calls.split(f'box stop-peer 424242 {uid} org.example.api\n')
            self.assertEqual(len(before), 2)
            self.assertGreaterEqual(before[0].count(f'am force-stop --user {profile} org.example.api\n'), 2)
            self.assertIn('box ls -1', before[1])
            (self.root / 'calls').unlink()

    def test_persistent_plugin_when_it_is_the_current_batch_item(self):
        (self.root / 'installed').touch()
        self.fake_proc(10123)
        result = self.clone(peers=['org.example.api'], FULL_GROUP=1, SURVIVOR='stop',
                            SURVIVOR_PACKAGE=PKG, PLUGIN_UID=10123)
        self.assertEqual(result.returncode, 0, result.stderr)
        calls = (self.root / 'calls').read_text().split('box cp')[0]
        self.assertIn(f'box stop-peer 424242 10123 {PKG}\n', calls)

    def test_unselected_uid_sibling_prevents_native_stop(self):
        (self.root / 'installed').touch()
        self.fake_proc(10123)
        result = self.clone(peers=['org.example.api'], ACTIVE_PLUGIN_USER=0, SURVIVOR='stop', PLUGIN_UID=10123)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('org.example.api.debug', result.stderr)
        calls = (self.root / 'calls').read_text()
        self.assertNotIn('box stop-peer', calls)
        self.assertNotIn('box cp', calls)

    def test_peer_stop_refused_must_not_bypass_scan(self):
        (self.root / 'installed').touch()
        self.fake_proc(10123)
        result = self.clone(peers=['org.example.api'], ACTIVE_PLUGIN_USER=0, SURVIVOR='deny', FULL_GROUP=1)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('PID 424242', result.stderr)
        calls = (self.root / 'calls').read_text()
        self.assertIn('box stop-peer', calls)
        self.assertNotIn('box cp', calls)

    def test_unconfirmed_or_unverified_peer_is_not_stopped(self):
        (self.root / 'installed').touch()
        self.fake_proc(10123)
        for peers in ([], ['org.example.api']):
            result = self.clone(peers=peers, ACTIVE_PLUGIN_USER=0, PEER_PM_FAIL=1)
            self.assertNotEqual(result.returncode, 0)
            calls = (self.root / 'calls').read_text()
            self.assertNotIn('am force-stop --user 0 org.example.api', calls)
            self.assertNotIn('box cp', calls)

    def test_concurrent_install_between_package_checks_aborts(self):
        self.fresh()
        result = self.clone(RACE=1)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('Destination changed', result.stderr)
        self.assertNotIn('install-existing', (self.root / 'calls').read_text())

    def test_idempotent_install_cannot_authorize_overwriting_files(self):
        self.fresh()
        saved = self.pair(PATHS[0])[1] / 'cache' / 'keep'
        saved.write_text('user data')
        result = self.clone()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('Review', result.stderr)
        self.assertEqual(saved.read_text(), 'user data')
        self.assertNotIn('box move', (self.root / 'calls').read_text())

    def test_no_clobber_at_publication_and_rollback(self):
        self.fresh()
        src, dst = self.pair(PATHS[0])
        (src / 'earlier').write_text('staged')
        result = self.clone(COLLISION=1)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual((dst / '.hidden file').read_text(), 'late\n')
        self.assertFalse((dst / 'earlier').exists())
        self.assertTrue((dst / 'cache').is_dir())
        self.assert_recovery(result)
        self.assertEqual((src / 'earlier').read_text(), 'staged')

    def test_data_created_during_install_swap_is_not_discarded(self):
        self.fresh()
        result = self.clone(LATE_DATA=1)
        self.assertNotEqual(result.returncode, 0)
        self.assertTrue((self.pair(PATHS[0])[1] / 'cache/late').exists())
        self.assert_recovery(result)

    def test_post_staging_stop_is_verified(self):
        (self.root / 'installed').touch()
        result = self.clone(RESTART=1)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('still running', result.stderr)
        calls = (self.root / 'calls').read_text()
        self.assertIn('box cp', calls)
        self.assertNotIn('box move', calls)
        self.assertFalse(list(self.root.rglob('.nb-clone.*')))

    def test_missing_or_partial_proc_is_not_evidence_of_exit(self):
        (self.root / 'installed').touch()
        pid = self.root / 'proc/1234'
        pid.mkdir()
        for status in (None, 'Uid: 123', 'Uid: 0 bad 0 0', 'Name: unknown'):
            if status is not None:
                (pid / 'status').write_text(status + '\n')
            self.assertNotEqual(self.clone().returncode, 0, status)
        shutil.rmtree(self.root / 'proc')
        self.assertNotEqual(self.clone().returncode, 0)
        self.assertNotIn('box cp', (self.root / 'calls').read_text())

    def test_ambiguous_target_is_not_an_install(self):
        for error in ('LIST_FAILED', 'PATH_FAILED'):
            result = self.clone(**{error: '1'})
            self.assertNotEqual(result.returncode, 0)
            self.assertIn('Cannot verify destination', result.stderr)
            self.assertNotIn('install-existing', (self.root / 'calls').read_text())

    def test_install_splits_and_replace_all_five_trees(self):
        self.fresh()
        src, _ = self.pair(PATHS[0])
        (src / 'cache').mkdir()
        (src / 'link').symlink_to('.hidden file')
        result = self.clone()
        self.assertEqual(result.returncode, 0, result.stderr)
        calls = (self.root / 'calls').read_text()
        self.assertIn(f'pm install-existing --user 10 {PKG}', calls)
        self.assertIn(f'am force-stop --user 0 {PKG}', calls)
        self.assertIn(f'am force-stop --user 10 {PKG}', calls)
        self.assertIn('1010123:1010123', calls)
        self.assertIn('1010123:1020123', calls)
        self.assertIn('chcon -Rh u:object_r:app_data_file:s0:c123,c456', calls)
        self.assertTrue((self.pair(PATHS[0])[1] / 'link').is_symlink())
        for tree in PATHS:
            src, dst = self.pair(tree)
            for path in [src, dst]:
                self.assertEqual((path / '.hidden file').read_text(), tree)
                self.assertFalse((path / 'stale').exists())

    def test_absent_source_must_not_install_or_stop_either_copy(self):
        result = self.clone(source='10', target='0')
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('Source package is not installed', result.stderr)
        calls = (self.root / 'calls').read_text()
        self.assertNotIn('install-existing', calls)
        self.assertNotIn('force-stop', calls)

    def test_secondary_profile_to_owner(self):
        (self.root / 'installed').touch()
        result = self.clone(source='10', target='0')
        self.assertEqual(result.returncode, 0, result.stderr)
        for tree in PATHS:
            owner, secondary = self.pair(tree)
            self.assertEqual((owner / 'stale').read_text(), 'old')
            self.assertEqual((secondary / 'stale').read_text(), 'old')
            self.assertFalse((owner / '.hidden file').exists())

    def test_private_space_only_install_into_owner(self):
        self.fresh(0)
        result = self.clone(source='10', target='0', MISSING_USER='0')
        self.assertEqual(result.returncode, 0, result.stderr)
        calls = (self.root / 'calls').read_text()
        self.assertIn(f'pm install-existing --user 0 {PKG}', calls)
        self.assertIn('chown -Rh 10123:10123 ', calls)
        for tree in PATHS:
            owner, private = self.pair(tree)
            self.assertEqual((owner / 'stale').read_text(), (private / 'stale').read_text())
            self.assertFalse((owner / '.hidden file').exists())

    def test_empty_pm_path_with_zero_status_triggers_install(self):
        self.fresh()
        result = self.clone(ABSENT_STATUS='0')
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertTrue((self.root / 'installed').exists())

    def test_rollback_preserves_additions_in_retracted_directories(self):
        (self.root / 'installed').touch()
        src, dst = self.pair(PATHS[3])
        (src / 'dir').mkdir()
        result = self.clone(NESTED_WRITE=1)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual((dst / 'stale').read_text(), 'old')
        kept = list(dst.parent.glob('.nb-clone.*/new/dir/late'))
        self.assertEqual(len(kept), 1, result.stderr)
        self.assertEqual(kept[0].read_text(), 'late\n')
        self.assertIn(str(kept[0].parents[2]), result.stderr)

    def test_rollback_after_partial_swap(self):
        (self.root / 'installed').touch()
        shutil.rmtree(self.pair(PATHS[4])[0])
        shutil.rmtree(self.pair(PATHS[2])[1])
        result = self.clone(MOVE_ERROR='1')
        self.assertNotEqual(result.returncode, 0)
        self.assertNotIn('install-existing', (self.root / 'calls').read_text())
        for tree in PATHS:
            dst = self.pair(tree)[1]
            if tree == PATHS[2]:
                self.assertFalse(dst.exists())
            else:
                self.assertEqual((dst / 'stale').read_text(), 'old')
                self.assertFalse((dst / '.hidden file').exists())
        self.assert_recovery(result)

    def test_write_after_retraction_check_survives_rollback(self):
        (self.root / 'installed').touch()
        shutil.rmtree(self.pair(PATHS[2])[1])
        for tree in PATHS[2:4]:
            (self.pair(tree)[0] / 'dir').mkdir()
        result = self.clone(MOVE_ERROR=1, LATE_ROLLBACK=1)
        self.assertTrue((self.root / 'injected').exists(), result.stderr)
        self.assert_recovery(result, PATHS[2:4])
        self.assertIn('Retracted tree changed', result.stderr)
        calls = (self.root / 'calls').read_text().splitlines()
        for tree in PATHS[2:4]:
            dst = self.pair(tree)[1]
            new, = dst.parent.glob('.nb-clone.*/new')
            self.assertTrue(any(c.startswith(f'box prune {new.parent} new box ') for c in calls))
            self.assertEqual((new / 'dir/late').read_text(), 'late')
            self.assertFalse((dst / 'dir').exists())
        self.assertFalse(self.pair(PATHS[2])[1].exists())
        self.assertEqual((self.pair(PATHS[3])[1] / 'stale').read_text(), 'old')

    def test_refuse_invalid_target_or_locked_profile(self):
        for target in ['0', '-1', '00', '2;id']:
            self.assertNotEqual(self.clone(target).returncode, 0)
        self.assertNotEqual(self.clone(STATE='RUNNING_LOCKED').returncode, 0)
        self.assertNotIn('force-stop', (self.root / 'calls').read_text())

    def test_other_profile_cannot_start_a_concurrent_clone(self):
        import fcntl
        (self.root / 'installed').touch()
        fd = os.open(self.root / 'data/user', os.O_RDONLY)
        try:
            fcntl.flock(fd, fcntl.LOCK_EX | fcntl.LOCK_NB)
            result = self.clone(source='10', target='0')
            self.assertNotEqual(result.returncode, 0)
            self.assertIn('clone lock', result.stderr)
            self.assertNotIn('force-stop', (self.root / 'calls').read_text())
        finally:
            os.close(fd)
        self.assertEqual(self.clone(source='10', target='0').returncode, 0)

    def test_split_mismatch(self):
        self.assertNotEqual(self.clone(MISMATCH='1').returncode, 0)
        self.assertNotIn('force-stop', (self.root / 'calls').read_text())

    def test_recreated_destination_during_staging_is_not_overwritten(self):
        (self.root / 'installed').touch()
        result = self.clone(RECREATE='1')
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('Directory changed', result.stderr)
        self.assertTrue((self.pair(PATHS[0])[1] / 'recreated').exists())
        for tree in PATHS[1:]:
            self.assertTrue((self.pair(tree)[1] / 'stale').exists())
        self.assertNotIn('box move', (self.root / 'calls').read_text())
        self.assertFalse(list(self.root.rglob('.nb-clone.*')))

    def test_copy_failure_preserves_existing_target(self):
        (self.root / 'installed').touch()
        self.assertNotEqual(self.clone(NO_SPACE='1').returncode, 0)
        for tree in PATHS:
            self.assertEqual((self.pair(tree)[1] / 'stale').read_text(), 'old')
        self.assertFalse(list(self.root.rglob('.nb-clone.*')))

    def test_unreadable_external_parent(self):
        src, dst = self.pair(PATHS[4])
        shutil.rmtree(src)
        result = self.clone(LIST_ERROR='1')
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual((dst / 'stale').read_text(), 'old')

    def test_unreadable_external_parent_without_existing_target(self):
        src, dst = self.pair(PATHS[3])
        shutil.rmtree(src)
        shutil.rmtree(dst)
        result = self.clone(LIST_ERROR='1')
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual((self.pair(PATHS[0])[1] / 'stale').read_text(), 'old')

    def test_missing_external_source_removes_stale_target_directory(self):
        (self.root / 'installed').touch()
        src, dst = self.pair(PATHS[4])
        shutil.rmtree(src)
        result = self.clone()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertFalse(dst.exists())

    def test_refuse_symlinked_destination(self):
        src, dst = self.pair(PATHS[2])
        shutil.rmtree(dst)
        dst.symlink_to(src)
        self.assertNotEqual(self.clone().returncode, 0)
        self.assertTrue((src / '.hidden file').is_file())


    def test_install_existing_reuses_even_a_huge_apk(self):
        self.fresh()
        result = self.clone(APK_SIZE=2**32 - 1)
        self.assertNotIn('box stat -c %s /base.apk', (self.root / 'calls').read_text())
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertTrue((self.root / 'installed').exists())

    def test_destination_is_confirmed_dead_before_data_moves(self):
        (self.root / 'installed').touch()
        # The destination never dies; the script must give up before staging anything
        # instead of racing a live app that could recreate files in the swapped trees.
        result = self.clone(STILL_RUNNING='always')
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('still running', result.stderr)
        calls = (self.root / 'calls').read_text()
        self.assertEqual(calls.count('am force-stop --user 10 org.example.app'), 1)
        self.assertNotIn('box cp', calls)
        for tree in PATHS:
            self.assertEqual((self.pair(tree)[1] / 'stale').read_text(), 'old')

    def test_destination_kill_is_polled_before_giving_up(self):
        (self.root / 'installed').touch()
        self.clone(STILL_RUNNING='always')
        self.assertGreaterEqual((self.root / 'calls').read_text().count('box sleep'), 9)

    def test_slowly_dying_destination_is_waited_for_and_then_cloned(self):
        (self.root / 'installed').touch()
        # Alive for the first two polls, then gone: the clone must proceed, not fail.
        result = self.clone(STILL_RUNNING='transient')
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertGreaterEqual((self.root / 'calls').read_text().count('box sleep'), 2)
        self.assertFalse((self.pair(PATHS[0])[1] / 'stale').exists())

    def test_other_uids_process_does_not_block_the_clone(self):
        (self.root / 'installed').touch()
        # A process of a different app (different UID) must not count as the destination.
        (self.root / 'proc' / '424243').mkdir(parents=True)
        (self.root / 'proc' / '424243' / 'status').write_text('Name:\tother\nUid:\t99999\t99999\t99999\t99999\n')
        result = self.clone()
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_source_and_destination_are_both_stopped_before_staging(self):
        self.fresh()
        result = self.clone()
        self.assertEqual(result.returncode, 0, result.stderr)
        calls = (self.root / 'calls').read_text().splitlines()
        first_copy = next(i for i, c in enumerate(calls) if c.startswith('box cp'))
        self.assertIn('am force-stop --user 0 org.example.app', calls[:first_copy])
        self.assertIn('am force-stop --user 10 org.example.app', calls[:first_copy])


    def test_huge_app_sizes_report_exact_kib_in_preview(self):
        (self.root / 'installed').touch()
        result = self.clone(mode='--preview', ENTRY_BYTES=3 * 1024**3)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout.split(), ['replace', str(15 * 1024**2)])

    def test_partial_or_invalid_measurements_omit_the_estimate(self):
        for env in ({'BLOCK_ERROR': '1'}, {'FIND_FAILS': '1'}, {'ENTRY_BYTES': 'not-a-number'}, {'BLOCKS': '12x'}):
            result = self.clone(mode='--preview', **env)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(result.stdout.split(), ['install', '-'], env)
            self.assertNotIn('force-stop', (self.root / 'calls').read_text())

    def test_real_sparse_and_hardlinked_copies(self):
        (self.root / 'installed').touch()
        src, dst = self.pair(PATHS[0])
        with (src / 'sparse').open('wb') as out:
            out.truncate(16 * 1024**2)
        content = src / 'hard link\nwith newline'
        content.write_bytes(b'x' * 1024**2)
        for n in range(5):
            os.link(content, src / str(n))
        result = self.clone(mode='--preview', REAL_SIZE=1)
        self.assertEqual(result.returncode, 0, result.stderr)
        kib = int(result.stdout.split()[1])
        self.assertGreaterEqual(kib, 22 * 1024)
        result = self.clone()
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual((dst / 'sparse').stat().st_size, 16 * 1024**2)
        self.assertLessEqual(sum(p.stat().st_blocks for p in dst.iterdir()), kib * 2)

    def test_boundary_and_wraparound_sizes(self):
        for size in (2**40 // 5 + 1, 2**42, 2**63 - 1):
            result = self.clone(mode='--preview', ENTRY_BYTES=size)
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(result.stdout.split(), ['install', '-'], size)

    def test_recheck_does_not_measure_or_lose_overwrite_status(self):
        (self.root / 'installed').touch()
        result = self.clone(mode='--recheck')
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout.split(), ['replace', '-'])
        calls = (self.root / 'calls').read_text()
        for command in ('box find', 'box stat -f', 'box df', 'force-stop', 'install-existing'):
            self.assertNotIn(command, calls)

    def test_unknown_estimate_does_not_hide_unsafe_source(self):
        self.fresh()
        src, _ = self.pair(PATHS[-1])
        shutil.rmtree(src)
        src.symlink_to(self.root)
        for mode in ('--preview', '--recheck', '--install'):
            result = self.clone(mode=mode, BLOCK_ERROR=1)
            self.assertNotEqual(result.returncode, 0)
            self.assertIn('Unsafe source path', result.stderr)
        self.assertNotIn('install-existing', (self.root / 'calls').read_text())


if __name__ == '__main__':
    unittest.main()
