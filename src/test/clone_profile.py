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
  force-stop) if [ -n "$GROW" ]; then touch grown; fi ;;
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
    case "$2:$3:$4" in
      -c:%u:*/10/org.example.app) echo 1010123; exit ;;
      -c:%u:*/0/org.example.app) echo 10123; exit ;;
      -c:%s:*) echo "${APK_SIZE:-1024}"; exit ;;
    esac ;;
  find)
    if [ -n "$INSTALL_ON_WALK" ]; then touch installed; fi
    if [ "$3" = -exec ] && [ -z "$REAL_SIZE" ]; then
        if [ -f grown ]; then echo '10485760 8'; else echo "${ENTRY_BYTES:-4096} ${BLOCKS:-8}"; fi
        if [ -n "$FIND_FAILS" ]; then exit 1; fi
        exit 0
    fi ;;
  df) if [ -n "$RACE" ]; then touch installed; fi
      echo 'Filesystem 1024-blocks Used Available Capacity Mounted on'
      echo "/dev/test 9999999999 4096 ${AVAIL_KB:-1048576} 1% /data"
      if [ -n "$DF_FAILS" ]; then exit 1; fi; exit 0 ;;
  chown) exit 0 ;;
  mv) if [ "$2" = -nT ]; then shift; fi
      case "$2" in
        */user/10/*/new/.hidden*) if [ -n "$COLLISION" ]; then
            dest=$3
            if [ -d "$dest" ]; then dest=$dest/${2##*/}; fi
            echo late > "$dest"
        fi ;;
      esac
      if [ -n "$LATE_DATA" ] && [ "${2%/cache}" != "$2" ]; then
        touch "$2/late"
      fi
      case "$2" in
        */user_de/*/new/*)
            if [ -n "$NESTED_WRITE" ]; then
                echo late > data/media/10/Android/obb/org.example.app/dir/late
                exit 1
            fi
            if [ -n "$MOVE_ERROR" ]; then touch space_exhausted; exit 1; fi ;;
      esac ;;
  cp)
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
if [ "$1" = -nT ]; then set -- mv "$@"; fi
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

    def clone(self, target='10', source='0', mode=None, **env):
        self.assertTrue(SCRIPT.exists(), 'Missing clone entry point')
        # Only the sandbox copy may use an alternate data root.
        script = SCRIPT.read_text().replace('base=/data\n', 'base=$PWD/data\n')
        self.assertIn('base=$PWD/data\n', script)
        # Only the sandbox copy may inspect a fake process table.
        script = script.replace('proc_root=/proc\n', 'proc_root=$PWD/proc\n')
        self.assertIn('proc_root=$PWD/proc\n', script)
        if mode is None:
            missing = target == env.get('MISSING_USER', '10') and not (self.root / 'installed').exists()
            mode = '--install' if missing else '--replace'
        fake_uid = int(target) * 100000 + 10123 if target.isdigit() else 1010123
        # Seed the fake process table before the script starts when the test asks for it.
        if env.get('STILL_RUNNING'):
            self.fake_proc(str(fake_uid))
        return subprocess.run([os.getenv('CLONE_SHELL', 'sh'), '-c', script, 'clone', 'box', mode, PKG, source, target, '10123'],
                              cwd=self.root,
                              env=dict(os.environ, PATH=f'{self.root}:/usr/bin:/bin',
                                       FAKE_UID=str(fake_uid), **{k: str(v) for k, v in env.items()}),
                              capture_output=True, text=True)

    def fake_proc(self, uid):
        (self.root / 'proc' / '424242').mkdir(parents=True, exist_ok=True)
        (self.root / 'proc' / '424242' / 'status').write_text(
            f'Name:\tfakeapp\nState:\tS (sleeping)\nUid:\t{uid}\t{uid}\t{uid}\t{uid}\n')
        (self.root / 'proc' / '424242' / 'hits').touch()

    def test_preview_is_read_only_and_distinguishes_install_from_replace(self):
        for expected in ('install', 'replace'):
            if expected == 'replace':
                (self.root / 'installed').touch()
            result = self.clone(mode='--preview')
            self.assertEqual(result.returncode, 0, result.stderr)
            self.assertEqual(result.stdout.split(), [expected, '20'])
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

    def test_source_must_also_be_stopped(self):
        (self.root / 'installed').touch()
        self.fake_proc('10123')
        result = self.clone()
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('Source app', result.stderr)
        self.assertNotIn('box cp', (self.root / 'calls').read_text())

    def test_recheck_sizes_after_force_stop(self):
        (self.root / 'installed').touch()
        result = self.clone(GROW=1, AVAIL_KB=100)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('Not enough free space', result.stderr)
        self.assertNotIn('box cp', (self.root / 'calls').read_text())

    def test_concurrent_install_during_measurement_aborts(self):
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
        self.assertNotIn('box mv', (self.root / 'calls').read_text())

    def test_no_clobber_at_publication_and_rollback(self):
        self.fresh()
        src, dst = self.pair(PATHS[0])
        (src / 'earlier').write_text('staged')
        result = self.clone(COLLISION=1)
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual((dst / '.hidden file').read_text(), 'late\n')
        self.assertFalse((dst / 'earlier').exists())
        self.assertTrue((dst / 'cache').is_dir())
        self.assertFalse(list(self.root.rglob('.nb-clone.*')))

    def test_data_created_during_install_swap_is_not_discarded(self):
        self.fresh()
        result = self.clone(LATE_DATA=1)
        self.assertNotEqual(result.returncode, 0)
        self.assertTrue((self.pair(PATHS[0])[1] / 'cache/late').exists())
        self.assertFalse(list(self.root.rglob('.nb-clone.*')))

    def test_malformed_free_space_aborts(self):
        self.fresh()
        for value in ('100 bogus', '1234567890123456789012', '00000', '-1'):
            self.assertNotEqual(self.clone(AVAIL_KB=value).returncode, 0, value)
        self.assertNotIn('install-existing', (self.root / 'calls').read_text())

    def test_post_staging_stop_is_verified(self):
        (self.root / 'installed').touch()
        result = self.clone(RESTART=1)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('still running', result.stderr)
        calls = (self.root / 'calls').read_text()
        self.assertIn('box cp', calls)
        self.assertNotIn('box mv', calls)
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


    def test_refuse_when_destination_storage_is_insufficient(self):
        (self.root / 'installed').touch()
        # replace needs 2 * 5 * 4 KiB = 40 KiB; leave one byte short
        result = self.clone(AVAIL_KB=39)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('Not enough free space', result.stderr)
        self.assertIn('needs 40 KiB, has 39 KiB', result.stderr)
        calls = (self.root / 'calls').read_text()
        self.assertNotIn('force-stop', calls)
        self.assertNotIn('box cp', calls)
        for tree in PATHS:
            self.assertEqual((self.pair(tree)[1] / 'stale').read_text(), 'old')

    def test_install_existing_reuses_even_a_huge_apk(self):
        self.fresh()
        result = self.clone(AVAIL_KB=40, APK_SIZE=2**32 - 1)
        self.assertNotIn('box stat -c %s /base.apk', (self.root / 'calls').read_text())
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertTrue((self.root / 'installed').exists())

    def test_install_refuses_when_data_would_not_fit(self):
        result = self.clone(AVAIL_KB=39)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('Not enough free space', result.stderr)
        self.assertNotIn('install-existing', (self.root / 'calls').read_text())

    def test_replace_needs_no_room_for_the_shared_apk(self):
        (self.root / 'installed').touch()
        result = self.clone(AVAIL_KB=40)
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_storage_check_is_bypassed_only_when_df_is_unreadable_in_preview(self):
        # A preview must never fail because of space; it only reports.
        result = self.clone(mode='--preview', AVAIL_KB=0)
        self.assertEqual(result.returncode, 0, result.stderr)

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


    def test_huge_app_sizes_do_not_overflow_the_space_check(self):
        # 3 GiB per tree x 5 = 15 GiB of data: beyond a 32-bit byte count. The check
        # must still refuse (30 GiB needed) rather than wrap around and pass.
        (self.root / 'installed').touch()
        result = self.clone(ENTRY_BYTES=3 * 1024**3, AVAIL_KB=29 * 1024 * 1024)
        self.assertNotEqual(result.returncode, 0, result.stderr)
        self.assertIn('Not enough free space', result.stderr)
        self.assertIn('needs 31457280 KiB', result.stderr)
        self.assertNotIn('box cp', (self.root / 'calls').read_text())

    def test_huge_app_sizes_report_exact_kib_in_preview(self):
        (self.root / 'installed').touch()
        result = self.clone(mode='--preview', ENTRY_BYTES=3 * 1024**3)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout.split(), ['replace', str(15 * 1024**2)])

    def test_huge_app_that_fits_is_cloned(self):
        (self.root / 'installed').touch()
        result = self.clone(ENTRY_BYTES=3 * 1024**3, AVAIL_KB=30 * 1024 * 1024)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertFalse((self.pair(PATHS[0])[1] / 'stale').exists())


    def test_preview_fails_closed_when_a_size_cannot_be_measured(self):
        for env in ({'FIND_FAILS': '1'}, {'ENTRY_BYTES': 'not-a-number'}, {'BLOCKS': '12x'}):
            result = self.clone(mode='--preview', **env)
            self.assertNotEqual(result.returncode, 0, env)
            self.assertIn('Cannot measure', result.stderr, env)
            self.assertNotIn('force-stop', (self.root / 'calls').read_text())

    def test_clone_refuses_when_free_space_cannot_be_determined(self):
        (self.root / 'installed').touch()
        result = self.clone(DF_FAILS='1')
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('Cannot determine free space', result.stderr)
        calls = (self.root / 'calls').read_text()
        self.assertNotIn('install-existing', calls)
        self.assertNotIn('box cp', calls)
        for tree in PATHS:
            self.assertEqual((self.pair(tree)[1] / 'stale').read_text(), 'old')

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
        self.assertNotEqual(self.clone(REAL_SIZE=1, AVAIL_KB=kib * 2 - 1).returncode, 0)
        self.assertTrue((dst / 'stale').exists())
        result = self.clone(REAL_SIZE=1, AVAIL_KB=kib * 2)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual((dst / 'sparse').stat().st_size, 16 * 1024**2)
        self.assertLessEqual(sum(p.stat().st_blocks for p in dst.iterdir()), kib * 2)

    def test_boundary_and_wraparound_sizes(self):
        for size in (2**40 // 5 + 1, 2**42, 2**63 - 1):
            result = self.clone(mode='--preview', ENTRY_BYTES=size)
            self.assertNotEqual(result.returncode, 0, size)
        (self.root / 'installed').touch()
        result = self.clone(AVAIL_KB=2**32, ENTRY_BYTES=2**31 + 1)
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_oversized_app_is_refused_rather_than_wrapping(self):
        # ~286 GiB per tree x 5 = ~1.4 TiB, past the 1 TiB guard: must fail, not wrap.
        result = self.clone(ENTRY_BYTES=300_000_000 * 1024)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('too large', result.stderr)
        self.assertNotIn('box cp', (self.root / 'calls').read_text())


if __name__ == '__main__':
    unittest.main()
