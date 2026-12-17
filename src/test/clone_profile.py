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
    def setUp(self):
        temp = tempfile.TemporaryDirectory(dir=Path.cwd())
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.mock('pm', '''
case "$1" in
  list)
    if [ -n "$LIST_FAILED" ]; then exit 1; fi
    echo package:org.example.app.debug
    if [ "$4" != "${MISSING_USER:-10}" ] || [ -e installed ] || [ -n "$PATH_FAILED" ]; then
        echo package:org.example.app
    fi ;;
  path)
    if [ "$3" = "${MISSING_USER:-10}" ] && [ ! -e installed ]; then exit "${ABSENT_STATUS:-1}"; fi
    echo package:/base.apk
    if [ "$3" != 10 ] || [ -z "$MISMATCH" ]; then echo package:/split.apk; fi ;;
  install-existing) touch installed ;;
  *) exit 1 ;;
esac''')
        self.mock('am', '''
case "$1" in
  get-started-user-state) echo "${STATE:-RUNNING_UNLOCKED}" ;;
  force-stop) : ;;
  *) exit 1 ;;
esac''')
        self.mock('ls', 'echo "u:object_r:app_data_file:s0:c123,c456 $2"')
        self.mock('chcon', ':')
        self.mock('restorecon', ':')
        self.mock('mkdir', '''
if [ -e space_exhausted ]; then exit 1; fi
exec /bin/mkdir "$@"''')
        self.mock('box', '''
case "$1" in
  ls) if [ -n "$LIST_ERROR" ]; then exit 1; fi ;;
  stat)
    case "$2:$3:$4" in
      -c:%u:*/10/org.example.app) echo 1010123; exit ;;
      -c:%u:*/0/org.example.app) echo 10123; exit ;;
    esac ;;
  chown) exit 0 ;;
  mv) case "$2" in
        */user_de/*/new/*) if [ -n "$MOVE_ERROR" ]; then touch space_exhausted; exit 1; fi ;;
      esac ;;
  cp)
    if [ -n "$NO_SPACE" ] && [ "${3#*/obb/}" != "$3" ]; then exit 1; fi
    if [ -n "$RECREATE" ] && [ "${3#*/obb/}" != "$3" ]; then
        dst=data/user/10/org.example.app
        # Some host mounts synthesize inode numbers from the pathname. Also
        # change mode so the replacement is distinguishable on those hosts.
        mv "$dst" "$dst.previous" && mkdir -m 0711 "$dst" && touch "$dst/recreated"
    fi ;;
esac
if [ -n "$TOYBOX" ]; then exec "$TOYBOX" "$@"; fi
exec "$@"''')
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

    def clone(self, target='10', source='0', mode=None, **env):
        self.assertTrue(SCRIPT.exists(), 'Missing clone entry point')
        # Only the sandbox copy may use an alternate data root.
        script = SCRIPT.read_text().replace('base=/data\n', 'base=$PWD/data\n')
        self.assertIn('base=$PWD/data\n', script)
        if mode is None:
            missing = target == env.get('MISSING_USER', '10') and not (self.root / 'installed').exists()
            mode = '--install' if missing else '--replace'
        return subprocess.run([os.getenv('CLONE_SHELL', 'sh'), '-c', script, 'clone', 'box', mode, PKG, source, target, '10123'],
                              cwd=self.root, env=dict(os.environ, PATH=f'{self.root}:/usr/bin:/bin', **env),
                              capture_output=True, text=True)

    def test_preview_is_read_only_and_distinguishes_install_from_replace(self):
        for expected in ('install', 'replace'):
            if expected == 'replace':
                (self.root / 'installed').touch()
            result = self.clone(mode='--preview')
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(result.stdout.strip(), expected)
            calls = (self.root / 'calls').read_text()
            for command in ('install-existing', 'force-stop', 'mktemp', 'box cp', 'box mv'):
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

    def test_ambiguous_target_is_not_an_install(self):
        for error in ('LIST_FAILED', 'PATH_FAILED'):
            result = self.clone(**{error: '1'})
            self.assertNotEqual(result.returncode, 0)
            self.assertIn('Cannot verify destination', result.stderr)
            self.assertNotIn('install-existing', (self.root / 'calls').read_text())

    def test_install_splits_and_replace_all_five_trees(self):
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
        result = self.clone(ABSENT_STATUS='0')
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertTrue((self.root / 'installed').exists())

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
        self.assertFalse(list(self.root.rglob('.nb-clone.*')))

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
        self.assertNotIn('box mv', (self.root / 'calls').read_text())
        self.assertFalse(list(self.root.rglob('.nb-clone.*')))

    def test_copy_failure_preserves_existing_target(self):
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


if __name__ == '__main__':
    unittest.main()
