import importlib.util
import json
import pathlib
import tempfile
import unittest

spec = importlib.util.spec_from_file_location('diagnostics', pathlib.Path(__file__).with_name('analyze-diagnostics.py'))
m = importlib.util.module_from_spec(spec)
spec.loader.exec_module(m)

class TimelineTest(unittest.TestCase):
    def test_bind_is_not_frame_and_reselection_is_not_first(self):
        def e(seq, ns, event, request, **extra):
            return dict(session='test', seq=seq, ns=ns*1000000, event=event, request=request, **extra)
        events = [e(1, 0, 'burst.open', 1, count=6),
                  e(2, 10, 'image.request', 2, burst=1, size=1600, format='RAW'),
                  e(3, 2000, 'image.bind', 2),
                  e(4, 2100, 'image.draw', 2),
                  e(5, 2200, 'image.frame_commit', 2),
                  e(6, 3000, 'image.request', 3, burst=1, size=1600, format='RAW'),
                  e(7, 3010, 'image.bind', 3),
                  e(8, 3020, 'image.frame_commit', 3)]
        with tempfile.TemporaryDirectory() as d:
            p = pathlib.Path(d)/'events.jsonl'
            p.write_text('\n'.join(json.dumps(e) for e in reversed(events)) + '\n{')
            result = m.analyze([p, p])
        self.assertEqual(result['events'], 8)
        self.assertEqual(result['malformed_lines'], 2)
        self.assertEqual(result['images'][0]['tap_to_first_frame_ms'], 2200)
        self.assertEqual(result['images'][0]['bind_ms'], 1990)
        self.assertIsNone(result['images'][1]['tap_to_first_frame_ms'])
        self.assertEqual(result['viewers'], [])

    def test_summary_sequences_do_not_replace_detailed_events(self):
        detail = [dict(session=1, seq=seq, ns=seq*1000000, event=event, request=42)
                  for seq, event in enumerate(('task.enqueue', 'task.start'), 1)]
        summaries = [dict(row, event=name, request=0)
                     for row, name in zip(detail, ('operation', 'transfer'))]
        expected = self.run_timeline(detail)
        self.assertEqual(self.run_timeline(detail + summaries), expected)
        self.assertEqual(self.run_timeline(summaries + detail), expected)

    def test_missing_frame_stays_unknown(self):
        with tempfile.TemporaryDirectory() as d:
            p = pathlib.Path(d)/'events.jsonl'
            p.write_text(json.dumps(dict(session='test', seq=1, ns=0, event='image.request',
                                       request=1, burst=2, size=1600, format='JPEG', dropped=3)))
            result = m.analyze([p])
        self.assertIsNone(result['images'][0]['frame_commit_ms'])
        self.assertEqual(result['dropped'], 3)

    def viewer_row(self, seq, event, request=1, session='view', ns=None, **extra):
        return dict(session=session, seq=seq, request=request, event='viewer.' + event,
                    ns=(seq if ns is None else ns)*1000000, **extra)

    def viewer_stage(self, first, stage, request=1, session='view', hardware=True):
        return [self.viewer_row(first + i, name, request, session, stage=stage, **fields)
                for i, (name, fields) in enumerate((('start', {}),
                       ('decoded', dict(width=21, height=12, allocation_bytes=1008)),
                       ('bind', {}), ('draw', dict(hardware=hardware)), ('frame_commit', {})))]

    def run_viewers(self, events):
        return self.run_timeline(events)['viewers']

    def run_timeline(self, events):
        with tempfile.TemporaryDirectory() as d:
            p = pathlib.Path(d)/'events.jsonl'
            p.write_text('\n'.join(json.dumps(e) for e in reversed(events)))
            result = m.analyze([p, p])
            self.assertFalse(any(span['stage'] == 'viewer' for span in result['longest_spans']))
            return result

    def test_dual_frame_and_original_after_superseded_preview(self):
        events = [self.viewer_row(1, 'open', origin='grid'),
                  *self.viewer_stage(2, 'preview'), *self.viewer_stage(7, 'original'),
                  self.viewer_row(12, 'open', request=2, origin='other'),
                  self.viewer_row(13, 'end', request=2, stage='preview', reason='superseded'),
                  *self.viewer_stage(14, 'original', request=2)]
        first, second = self.run_viewers(events)
        self.assertEqual(first['origin'], 'grid')
        self.assertEqual(first['first_frame_commit_ms'], 5)
        self.assertEqual(first['preview']['status'], 'committed')
        self.assertEqual(first['preview']['start_to_decode_ms'], 1)
        self.assertEqual(first['preview']['open_to_bind_ms'], 3)
        self.assertEqual(first['original']['allocation_bytes'], 1008)
        self.assertEqual(first['original']['open_to_frame_commit_ms'], 10)
        self.assertEqual(second['origin'], 'other')
        self.assertEqual(second['preview']['status'], 'superseded')
        self.assertEqual(second['first_frame_commit_ms'], 6)

    def test_incomplete_out_of_order_and_old_submissions_stay_unknown(self):
        for omitted in ('viewer.open', 'viewer.draw', 'viewer.frame_commit'):
            with self.subTest(omitted=omitted):
                events = [self.viewer_row(1, 'open', origin='grid'),
                          *self.viewer_stage(2, 'preview')]
                row, = self.run_viewers([e for e in events if e['event'] != omitted])
                self.assertEqual(row['preview']['status'], 'missing')
                self.assertIsNone(row['first_frame_commit_ms'])
        for mutation in ('reversed', 'duplicate', 'conflicting', 'old', 'software', 'wrong stage'):
            with self.subTest(mutation=mutation):
                events = [self.viewer_row(1, 'open', origin='grid'),
                          *self.viewer_stage(2, 'preview', hardware=mutation != 'software')]
                if mutation == 'reversed':
                    events[-1]['ns'] = 1_500_000
                elif mutation == 'duplicate':
                    events.append(self.viewer_row(7, 'frame_commit', stage='preview'))
                elif mutation == 'conflicting':
                    events.append({**events[-1], 'ns': 7_000_000})
                elif mutation == 'old':
                    events.append(self.viewer_row(7, 'end', ns=5, stage='preview', reason='detached'))
                elif mutation == 'wrong stage':
                    events[-1]['stage'] = 'secret-path'
                row, = self.run_viewers(events)
                self.assertEqual(row['preview']['status'],
                                 'missing' if mutation == 'wrong stage' else 'invalid')
                self.assertIsNone(row['first_frame_commit_ms'])
                self.assertNotIn('secret-path', repr(row))

    def test_sessions_and_partial_failure_are_separate(self):
        events = [self.viewer_row(1, 'open', session='one', origin='grid'),
                  *self.viewer_stage(2, 'preview', session='one'),
                  self.viewer_row(7, 'end', session='one', stage='original', reason='failed'),
                  self.viewer_row(1, 'open', session='two', origin='other'),
                  self.viewer_row(2, 'end', session='two', stage='preview', reason='failed'),
                  *self.viewer_stage(3, 'original', session='two')]
        one, two = self.run_viewers(events)
        self.assertEqual(one['original']['status'], 'failed')
        self.assertEqual(two['preview']['status'], 'failed')
        self.assertEqual(one['first_frame_commit_ms'], 5)
        self.assertEqual(two['first_frame_commit_ms'], 6)

    def test_original_bind_replaces_preview_even_without_end(self):
        for preview_commit_ms, late_duplicate in ((6, False), (9, False), (6, True)):
            with self.subTest(preview_commit_ms=preview_commit_ms, late_duplicate=late_duplicate):
                preview = self.viewer_stage(2, 'preview')
                original = self.viewer_stage(7, 'original')
                for event, ns in zip(original, (6, 7, 8, 10, 11)):
                    event['ns'] = ns*1000000
                # Relative to open at 1 ms, the first valid original commit is 10 ms.
                preview[-1]['ns'] = (preview_commit_ms + 1)*1000000
                if late_duplicate:
                    preview.append(self.viewer_row(12, 'frame_commit', ns=10, stage='preview'))
                row, = self.run_viewers([self.viewer_row(1, 'open', origin='grid'),
                                        *preview, *original])
                self.assertEqual(row['original']['open_to_frame_commit_ms'], 10)
                self.assertEqual(row['first_frame_commit_ms'], 6 if preview_commit_ms == 6 else 10)
                self.assertEqual(row['preview']['status'],
                                 'committed' if preview_commit_ms == 6 else 'superseded')
                self.assertEqual(row['preview']['open_to_frame_commit_ms'],
                                 6 if preview_commit_ms == 6 else None)

    def test_dropped_preview_commit_stays_missing_after_original_bind(self):
        preview = self.viewer_stage(2, 'preview')
        original = self.viewer_stage(7, 'original')
        opened = self.viewer_row(1, 'open', origin='grid')
        complete, = self.run_viewers([opened, *preview, *original])
        self.assertEqual(complete['preview']['open_to_frame_commit_ms'], 5)

        original[-1]['dropped'] = 1
        partial, = self.run_viewers([opened, *preview[:-1], *original])
        self.assertEqual(partial['preview']['status'], 'missing')
        self.assertIsNone(partial['preview']['open_to_frame_commit_ms'])
        self.assertEqual(partial['first_frame_commit_ms'], 10)

        ended = self.viewer_row(12, 'end', ns=6, stage='preview', reason='superseded')
        explicit, = self.run_viewers([opened, *preview[:-1], ended, *original])
        self.assertEqual(explicit['preview']['status'], 'superseded')
        self.assertIsNone(explicit['preview']['open_to_frame_commit_ms'])
        self.assertEqual(explicit['first_frame_commit_ms'], 10)

    def test_unavailable_frame_retains_only_an_observed_draw(self):
        for observed in (False, True):
            with self.subTest(observed=observed):
                events = [self.viewer_row(1, 'open', origin='other'),
                          *self.viewer_stage(2, 'preview', hardware=False)[:4 if observed else 3],
                          self.viewer_row(7, 'end', stage='preview', reason='unavailable')]
                row, = self.run_viewers(events)
                self.assertEqual(row['preview']['status'], 'unavailable')
                self.assertEqual(row['preview']['open_to_draw_ms'], 4 if observed else None)
                self.assertIsNone(row['first_frame_commit_ms'])

    @staticmethod
    def event(seq, ns, name, request, **fields):
        return dict(session='view', seq=seq, ns=ns*1000000, event=name, request=request, **fields)

    def admission_fixture(self):
        e = self.event
        return [
            self.viewer_row(1, 'open', ns=1, origin='grid'),
            e(2, 2, 'task.start', 20, pool='MainActivity.actions'),
            self.viewer_row(3, 'start', ns=3, parent=20, stage='preview', dropped=0),
            e(4, 4, 'repository.preview.start', 21, parent=20),
            e(5, 5, 'repository.admission_start', 22, parent=21, lane='serial'),
            e(6, 7, 'raw.extract.start', 23, parent=21),
            e(7, 8, 'raw.extract.end', 23, parent=23),
            e(8, 9, 'repository.admission_end', 22, parent=21, lane='serial',
              outcome='acquired', wait_ns=1000000, dropped=0),
            e(9, 10, 'repository.preview.end', 21, parent=21),
            self.viewer_row(10, 'decoded', ns=11, stage='preview',
                            width=40, height=20, allocation_bytes=3200),
            self.viewer_row(11, 'start', ns=13, parent=20, stage='original'),
            e(12, 14, 'repository.sourcePreview.start', 24, parent=20),
            e(13, 15, 'repository.admission_start', 25, parent=24, lane='serial'),
            e(14, 23, 'repository.admission_end', 25, parent=24, lane='serial',
              outcome='acquired', wait_ns=3000000),
            e(15, 24, 'repository.sourcePreview.end', 24),
            self.viewer_row(16, 'decoded', ns=25, stage='original',
                            width=40, height=20, allocation_bytes=3200),
            e(17, 26, 'task.end', 20, pool='MainActivity.actions'),
        ]

    def test_each_viewer_stage_joins_only_its_complete_spans_beyond_top_thirty(self):
        rows = self.admission_fixture()
        rows.append(self.event(90, 1, 'task.enqueue', 20, pool='MainActivity.actions'))
        for i in range(35):
            seq = 100+i*2
            rows.extend([self.event(seq, 50+i, 'raw.extract.start', 50+i, parent=999),
                         self.event(seq+1, 150+i, 'raw.extract.end', 50+i)])
        result = self.run_timeline(rows)
        viewer, = result['viewers']
        self.assertEqual(viewer['preview']['admission'],
                         dict(status='acquired', lane='serial', wait_ms=1))
        self.assertEqual(viewer['original']['admission'],
                         dict(status='acquired', lane='serial', wait_ms=3))
        self.assertCountEqual([v['stage'] for v in viewer['preview']['repository_spans']],
                              ('repository.preview', 'raw.extract'))
        self.assertEqual([v['stage'] for v in viewer['original']['repository_spans']],
                         ['repository.sourcePreview'])
        self.assertGreater(len(result['spans']), 30)
        task, = [span for span in result['spans'] if span['stage'] == 'task']
        self.assertEqual(task['enqueue_to_start_ms'], 1)
        self.assertTrue(all(span['request'] != 23 for span in result['longest_spans']))

    def test_candidate_admission_keeps_one_wait_and_both_reasons(self):
        for change in (None, 'missing', 'invalid', 'wrong_lane'):
            with self.subTest(change=change):
                rows = self.admission_fixture()
                rows[4]['lane'] = 'viewer'
                rows[7].update(lane='viewer', reason_bits=3)
                if change == 'missing':
                    del rows[7]['reason_bits']
                elif change == 'invalid':
                    rows[7]['reason_bits'] = 4
                elif change == 'wrong_lane':
                    rows[7]['lane'] = 'normal'
                viewer, = self.run_timeline(rows)['viewers']
                expected = (dict(status='acquired', lane='viewer', wait_ms=1, reason_bits=3)
                            if change is None else None)
                self.assertEqual(viewer['preview']['admission'], expected)
                self.assertEqual(viewer['original']['admission'],
                                 dict(status='acquired', lane='serial', wait_ms=3))

    def test_missing_ambiguous_dropped_and_restarted_work_stays_unknown(self):
        for case in ('parent', 'missing parent scope', 'task end', 'wrong pool', 'start only',
                     'two attempts', 'recording restart', 'dropped', 'two viewers', 'missing open',
                     'orphan start', 'ambiguous scope'):
            with self.subTest(case=case):
                rows = self.admission_fixture()
                if case == 'parent':
                    rows[2].pop('parent')
                elif case == 'missing parent scope':
                    rows = [e for e in rows if e['seq'] != 4]
                elif case == 'task end':
                    rows.pop()
                elif case == 'wrong pool':
                    rows[1]['pool'] = rows[-1]['pool'] = 'MainActivity.images'
                elif case == 'start only':
                    rows = [e for e in rows if e['seq'] != 8]
                elif case == 'two attempts':
                    rows += [dict(rows[4], seq=40, request=30), dict(rows[7], seq=41, request=30)]
                elif case == 'recording restart':
                    rows += [self.event(40, 6, 'session', 0)]
                elif case == 'dropped':
                    rows[2]['dropped'], rows[9]['dropped'] = 0, 1
                elif case == 'two viewers':
                    rows += [self.viewer_row(40, 'start', ns=6, request=2, stage='preview', parent=20)]
                elif case == 'missing open':
                    rows.pop(0)
                elif case == 'orphan start':
                    rows[4]['parent'] = 999
                elif case == 'ambiguous scope':
                    rows += [self.event(40, 5, 'repository.preview.start', 26, parent=20),
                             self.event(41, 9, 'repository.preview.end', 26)]
                viewer = self.run_viewers(rows)[0]
                self.assertIsNone(viewer['preview']['admission'])

    def test_bypasses_and_cancel_observed_after_ui_end(self):
        rows = self.admission_fixture()
        rows = [e for e in rows if e['seq'] not in (5, 8, 12, 13, 14, 15)]
        rows += [self.event(30, 5, 'repository.admission_bypass', 22, parent=21,
                            reason='prepared_hit'),
                 self.event(31, 15, 'repository.admission_bypass', 25, parent=20,
                            reason='jpeg_full')]
        viewer, = self.run_viewers(rows)
        self.assertEqual(viewer['preview']['admission'],
                         dict(status='bypassed', reason='prepared_hit', wait_ms=None))
        self.assertEqual(viewer['original']['admission'],
                         dict(status='bypassed', reason='jpeg_full', wait_ms=None))
        for outcome in ('cancelled', 'interrupted'):
            rows = self.admission_fixture()[:9] + [self.event(17, 26, 'task.end', 20,
                                                             pool='MainActivity.actions')]
            rows[7]['outcome'] = outcome
            rows += [self.viewer_row(30, 'end', ns=6, stage='preview', reason='detached')]
            viewer, = self.run_viewers(rows)
            self.assertEqual(viewer['preview']['admission'],
                             dict(status=outcome, lane='serial', wait_ms=1))
            self.assertIsNone(viewer['preview']['open_to_frame_commit_ms'])

    def test_complete_legacy_lock_waits_outside_top_thirty(self):
        rows = self.admission_fixture()
        rows += [self.event(30, 5, 'repository.lock_wait', 21, parent=21),
                 self.event(31, 7, 'repository.lock_acquired', 21, parent=21),
                 self.event(32, 32, 'repository.lock_wait', 40),
                 self.event(33, 31, 'repository.lock_acquired', 40),
                 self.event(34, 33, 'repository.lock_wait', 41),
                 self.event(35, 34, 'repository.lock_wait', 42),
                 self.event(36, 35, 'repository.lock_wait', 42),
                 self.event(37, 36, 'repository.lock_acquired', 42)]
        for i in range(35):
            seq = 100+i*2
            rows += [self.event(seq, 50+i, 'raw.extract.start', 50+i),
                     self.event(seq+1, 150+i, 'raw.extract.end', 50+i)]
        result = self.run_timeline(rows)
        waits = [span for span in result['spans'] if span['stage'] == 'lock']
        self.assertEqual([(w['request'], w['parent'], w['ms']) for w in waits], [(21, 20, 2)])
        self.assertFalse(any(span['stage'] == 'lock' for span in result['longest_spans']))

    def test_preview_never_claims_following_stage_or_work_outside_its_ancestor(self):
        rows = [e for e in self.admission_fixture() if e['event'] != 'viewer.decoded'
                or e['stage'] != 'preview']
        rows += [self.viewer_row(30, 'end', ns=25.5, stage='preview', reason='superseded'),
                 self.event(31, 10.5, 'raw.inspect.start', 40, parent=21),
                 self.event(32, 11, 'raw.inspect.end', 40),
                 self.event(33, 10.6, 'repository.admission_bypass', 42, parent=21,
                            reason='prepared_hit')]
        viewer, = self.run_viewers(rows)
        self.assertCountEqual([span['request'] for span in viewer['preview']['repository_spans']],
                              [21, 23])
        self.assertEqual([span['request'] for span in viewer['original']['repository_spans']], [24])
        self.assertEqual(viewer['preview']['admission']['wait_ms'], 1)
        rows = [e for e in rows if e['request'] != 22]
        viewer, = self.run_viewers(rows)
        self.assertIsNone(viewer['preview']['admission'])

    def test_late_abort_drops_or_missing_counter_make_wait_unknown(self):
        rows = self.admission_fixture()[:9] + [self.event(17, 26, 'task.end', 20,
                                                         pool='MainActivity.actions', dropped=1)]
        rows += [self.viewer_row(30, 'end', ns=6, stage='preview', reason='detached', dropped=0)]
        rows[7]['outcome'] = 'cancelled'
        rows[8]['dropped'] = 1
        rows[7]['dropped'] = 1
        viewer, = self.run_viewers(rows)
        self.assertIsNone(viewer['preview']['admission'])
        rows[7].pop('dropped')
        viewer, = self.run_viewers(rows)
        self.assertIsNone(viewer['preview']['admission'])
        rows[7]['dropped'] = 0
        viewer, = self.run_viewers(rows)
        self.assertEqual(viewer['preview']['admission']['wait_ms'], 1)

    def test_collided_span_id_leaves_independent_work_intact(self):
        rows = self.admission_fixture()
        rows += [self.event(30, 6, 'raw.inspect.start', 23, parent=21),
                 self.event(31, 9, 'raw.inspect.end', 23),
                 self.event(32, 40, 'raw.inspect.start', 40),
                 self.event(33, 43, 'raw.inspect.end', 40)]
        result = self.run_timeline(rows)
        viewer, = result['viewers']
        self.assertEqual([span['request'] for span in viewer['preview']['repository_spans']], [21])
        self.assertEqual(viewer['original']['admission']['wait_ms'], 3)
        self.assertTrue(any(span['request'] == 40 for span in result['spans']))


    def test_scroll_stop_requires_visible_matching_hardware_commit(self):
        def e(seq, ms, event, request, **fields):
            return dict(self.event(seq, ms, event, request, **{'dropped': 0, **fields}), session=1)

        rows = [e(1, 10, 'image.request', 1, size=320, scrolling=1),
                e(2, 11, 'image.request', 2, size=320, scrolling=1),
                e(3, 12, 'image.request', 3, size=320, scrolling=1),
                e(4, 13, 'image.request', 4, size=320, scrolling=1),
                e(5, 14, 'image.draw', 1, hardware=True),
                e(6, 15, 'image.frame_commit', 1),
                e(7, 16, 'scroll.frame_commit', 1, commit_ns=15_000_000),
                e(8, 19, 'scroll.stop', 5, surface=1, generation=9, grid=90, count=5, stop_ns=18_000_000),
                *[e(9+i, 20, 'scroll.cell', 5, position=i, image_request=request)
                  for i, request in enumerate((1, 2, 3, 0, 4))],
                e(14, 21, 'image.draw', 2, hardware=True),
                e(15, 23, 'image.frame_commit', 2),
                e(16, 24, 'scroll.frame_commit', 2, commit_ns=22_000_000),
                e(17, 25, 'image.draw', 3, hardware=False),
                e(18, 26, 'image.frame_commit', 3),
                e(19, 27, 'scroll.frame_commit', 3, commit_ns=26_000_000),
                e(20, 28, 'scroll.end', 5, reason_code=1, end_ns=28_000_000),
                e(21, 29, 'image.draw', 4, hardware=True),
                e(22, 30, 'image.frame_commit', 4),
                e(23, 31, 'scroll.frame_commit', 4, commit_ns=30_000_000)]
        stop, = self.run_timeline(rows)['scroll_stops']
        self.assertTrue(stop['snapshot_complete'])
        self.assertFalse(stop['observation_truncated'])
        self.assertEqual(stop['dropped'], 0)
        self.assertEqual([(c['state'], c['stop_to_frame_commit_ms']) for c in stop['cells']],
                         [('already_committed', None), ('committed_after_stop', 4),
                          ('no_matching_commit', None), ('unobserved_request', None),
                          ('no_matching_commit', None)])
        for changed in ([row for row in rows if row['seq'] != 9],
                        [{**row, 'image_request': []} if row['seq'] == 9 else row for row in rows]):
            invalid, = self.run_timeline(changed)['scroll_stops']
            self.assertFalse(invalid['snapshot_complete'])
            self.assertEqual(invalid['cells'], [])
        omitted = [row for row in rows if row['seq'] not in (15, 20)]
        open_stop, = self.run_timeline(omitted)['scroll_stops']
        self.assertTrue(open_stop['observation_truncated'])
        self.assertEqual(open_stop['cells'][1]['state'], 'no_matching_commit')

    def test_scroll_provider_calls_and_cancellation_are_independent(self):
        def e(seq, ms, event, request, **fields):
            return dict(self.event(seq, ms, event, request, **{'dropped': 0, **fields}), session=1)

        pool = 'MainActivity.images'
        rows = [e(1, 10, 'image.request', 1, size=320, scrolling=1),
                e(2, 11, 'task.enqueue', 2, pool=pool, parent=1),
                e(3, 12, 'task.start', 2, pool=pool),
                e(4, 13, 'thumbnail.provider.start', 3, parent=2),
                e(5, 18, 'scroll.cancel', 1, signal_ns=16_000_000, queue_removed=0),
                e(6, 18, 'thumbnail.call', 3, task=2, started_ns=14_000_000,
                  ended_ns=17_000_000, outcome=3),
                e(7, 25, 'thumbnail.provider.end', 3),
                e(8, 26, 'task.end', 2, pool=pool),
                e(9, 27, 'image.discard', 1),
                e(10, 30, 'image.request', 4, size=320, scrolling=1),
                e(11, 31, 'task.enqueue', 5, pool='MainActivity.importedTiles', parent=4),
                e(12, 32, 'scroll.cancel', 4, signal_ns=32_000_000, queue_removed=1),
                e(13, 33, 'task.cancel', 5),
                e(14, 34, 'image.request', 6, size=320, scrolling=1),
                e(15, 35, 'scroll.discard', 6, reason_code=2)]
        running, removed, late = self.run_timeline(rows)['scroll_requests']
        probe_pool = 'MainActivity.importedTiles'
        fallback, _, _ = self.run_timeline([
            *rows, e(16, 10, 'task.enqueue', 50, pool=probe_pool, parent=1),
            e(17, 11, 'task.start', 50, pool=probe_pool)])['scroll_requests']
        self.assertEqual(fallback['preparation_probe_queue_ms'], 1)
        self.assertEqual(fallback['load_thumbnail_call_count'], 1)
        self.assertEqual(running['queue_ms'], 1)
        self.assertEqual(running['load_thumbnail_call_count'], 1)
        call, = running['load_thumbnail_calls']
        self.assertEqual(call['duration_ms'], 3)
        self.assertEqual(call['outcome'], 3)
        self.assertTrue(call['cancellation_requested_during_call'])
        self.assertEqual(running['observed_late_discards'], [])
        self.assertEqual(removed['queue_removed'], 1)
        self.assertEqual(removed['load_thumbnail_call_count'], 0)
        self.assertEqual(removed['load_thumbnail_calls'], [])
        self.assertIsNone(removed['queue_ms'])
        self.assertEqual(late['observed_late_discards'], [2])
        self.assertIsNone(late['load_thumbnail_call_count'])
        self.assertIsNone(late['queue_removed'])
        duplicate = e(16, 11, 'task.enqueue', 2, pool=pool, parent=1)
        ambiguous, _, _ = self.run_timeline([*rows, duplicate])['scroll_requests']
        self.assertIsNone(ambiguous['task'])
        self.assertEqual(ambiguous['load_thumbnail_calls'], [])


    def test_scroll_bounds_cancelled_snapshot_and_recorder_epochs(self):
        def e(seq, ms, event, request, **fields):
            return dict(self.event(seq, ms, event, request, **{'dropped': 0, **fields}), session=1)

        rows = [e(1, 1, 'session', 0),
                e(2, 10, 'image.request', 1, size=320, scrolling=1),
                e(3, 18, 'scroll.stop', 5, stop_ns=17_000_000, surface=2, grid=21, count=1),
                e(4, 19, 'scroll.cell', 5, position=0, image_request=1),
                e(5, 21, 'image.draw', 1, hardware=True),
                e(6, 22, 'image.frame_commit', 1),
                e(7, 23, 'scroll.frame_commit', 1, commit_ns=22_000_000)]
        found, = self.run_timeline(rows)['scroll_stops']
        self.assertEqual(found['cells'][0]['stop_to_frame_commit_ms'], 5)
        for kind, changed in {
                'lost end': [*rows, e(8, 21, 'scroll.motion', 21, motion_ns=20_000_000)],
                'malformed end reason': [*rows, e(8, 21, 'scroll.end', 5,
                                                 end_ns=20_000_000, reason_code=True)],
                'next stop': [*rows, e(8, 21, 'scroll.stop', 6, stop_ns=20_000_000,
                                      surface=2, grid=21, count=0)],
                'restart': [*rows, e(8, 20, 'session', 0, started_ns=19_500_000)],
                'dropped': [{**row, 'dropped': 1} if row['ns'] >= 21_000_000 else row for row in rows],
                'rebind': [*rows, e(8, 20, 'scroll.release', 1, reason_code=1)],
                'detach': [*rows, e(8, 20, 'scroll.release', 1, reason_code=2)]}.items():
            with self.subTest(kind=kind):
                stop = self.run_timeline(changed)['scroll_stops'][0]
                self.assertIsNone(stop['cells'][0]['stop_to_frame_commit_ms'])
                if kind == 'dropped':
                    self.assertTrue(stop['observation_gap'])
                elif kind in ('rebind', 'detach'):
                    self.assertEqual(stop['cells'][0]['state'],
                                     'replaced' if kind == 'rebind' else 'detached')

    def test_scroll_missing_calls_are_unknown_and_repository_recycle_is_observed(self):
        def e(seq, ms, event, request, **fields):
            return dict(self.event(seq, ms, event, request, **{'dropped': 0, **fields}), session=1)

        pool = 'MainActivity.images'
        rows = [e(1, 10, 'image.request', 1, size=320, scrolling=1),
                e(2, 11, 'task.enqueue', 2, pool=pool, parent=1),
                e(3, 12, 'task.start', 2, pool=pool),
                e(4, 17, 'thumbnail.call', 3, task=2, started_ns=13_000_000,
                  ended_ns=16_000_000, outcome=1),
                e(5, 18, 'thumbnail.discard', 3, task=2),
                e(6, 19, 'task.end', 2, pool=pool, dropped=1),
                e(7, 20, 'image.request', 6, size=320, scrolling=1, dropped=1),
                e(8, 21, 'image.memory', 6, hit=True, dropped=1)]
        lost, memory = self.run_timeline([row for row in rows if row['seq'] != 4])['scroll_requests']
        self.assertIsNone(lost['load_thumbnail_call_count'])
        self.assertEqual(lost['load_thumbnail_calls'], [])
        self.assertEqual(lost['observed_late_discards'], [4])
        self.assertEqual(memory['load_thumbnail_call_count'], 0)
        trace, _ = self.run_timeline(rows)['scroll_requests']
        self.assertIsNone(trace['load_thumbnail_call_count'])
        self.assertIsNone(trace['load_thumbnail_calls'][0]['cancellation_requested_during_call'])
        new_recorder = [*rows, e(9, 14, 'session', 0)]
        split, _ = self.run_timeline(new_recorder)['scroll_requests']
        self.assertIsNone(split['load_thumbnail_call_count'])
        self.assertEqual(split['load_thumbnail_calls'], [])
        self.assertEqual(split['observed_late_discards'], [])
        # A provider task can finish while CancellationSignal.cancel() is still returning.
        # No cancellation row at this capture boundary is not proof of no overlap.
        interrupted_capture = [{**row, 'dropped': 0} for row in rows[:6]]
        undropped, = self.run_timeline(interrupted_capture)['scroll_requests']
        self.assertTrue(undropped['task_ended'])
        self.assertEqual(undropped['load_thumbnail_call_count'], 1)
        self.assertIsNone(undropped['load_thumbnail_calls'][0]['cancellation_requested_during_call'])
        before_call = e(10, 11, 'scroll.cancel', 1, signal_ns=11_000_000, queue_removed=0)
        observed, = self.run_timeline([*interrupted_capture, before_call])['scroll_requests']
        self.assertFalse(observed['load_thumbnail_calls'][0]['cancellation_requested_during_call'])


    def test_scroll_report_does_not_republish_untyped_input(self):
        raw_session = '1234abcd-a123-bb0b-c000-dd0011223344'
        secret = 'content://synthetic/private'
        path = '/storage/synthetic-private.jpg'

        def e(seq, name, request, **fields):
            return dict(self.event(seq, seq, name, request, **{'dropped': 0, **fields}),
                        session=raw_session)

        base = [
            e(1, 'scroll.stop', 10, surface=secret, generation={'path': path}, dropped=True,
              grid=21, count=0, stop_ns=100_000),
            e(2, 'image.request', 1, size=320, scrolling=1),
            e(3, 'task.enqueue', 2, pool='MainActivity.images', parent=1),
            e(4, 'scroll.cancel', 1, signal_ns=3_900_000, queue_removed=True),
            e(5, 'scroll.discard', 1, reason_code=2.0),
            e(6, 'image.request', 6, size=320, scrolling=True),
            e(7, 'image.request', 7, size=320, scrolling=1),
            e(8, 'task.enqueue', 8, pool='MainActivity.images', parent=7),
            e(9, 'task.start', 8, pool='MainActivity.images'),
            e(10, 'thumbnail.call', 9, task=8, started_ns=9_000_000,
              ended_ns=9_500_000, outcome=True),
            e(11, 'task.end', 8, pool='MainActivity.images'),
            {**e(12, 'scroll.stop', 15, surface=1, generation=0, grid=2, count=0, stop_ns=10_000),
             'session': path},
            {**e(13, 'scroll.stop', 16, surface=1, generation=0, grid=2, count=0, stop_ns=10_000),
             'request': {'uri': secret}},
        ]
        for value in (True, 1.0, secret, {'path': path}, -1, 2**64):
            with self.subTest(value=value):
                rows = [{**row, 'outcome': value} if row['seq'] == 10
                        else {**row, 'queue_removed': value} if row['seq'] == 4
                        else {**row, 'generation': value, 'dropped': value} if row['seq'] == 1
                        else row for row in base]
                result = self.run_timeline(rows)
                self.assertEqual(result['malformed_lines'], 2)
                stop, = result['scroll_stops']
                self.assertEqual(stop['session'], raw_session)
                self.assertEqual(stop['stop'], 10)
                self.assertIsNone(stop['surface'])
                self.assertIsNone(stop['generation'])
                self.assertIsNone(stop['dropped'])
                self.assertFalse(stop['snapshot_complete'])
                removed, called = result['scroll_requests']
                self.assertEqual((removed['request'], called['request']), (1, 7))
                self.assertIsNone(removed['queue_removed'])
                self.assertIsNone(removed['load_thumbnail_call_count'])
                self.assertIsNone(called['load_thumbnail_call_count'])
                self.assertEqual(called['load_thumbnail_calls'], [])
                self.assertEqual(removed['observed_late_discards'], [])
                new_report = json.dumps((result['scroll_stops'], result['scroll_requests']))
                self.assertNotIn(secret, new_report)
                self.assertNotIn(path, new_report)

        anonymous = [dict(row, session=1) for row in base if row['seq'] < 12]
        mixed = self.run_timeline([*base, *anonymous])
        self.assertEqual({row['session'] for row in mixed['scroll_requests']}, {1, raw_session})



    def test_scroll_task_without_identity_and_missing_drops_stay_unknown(self):
        def e(seq, name, request, **fields):
            return dict(self.event(seq, seq, name, request, **fields), session=1)

        pool = 'MainActivity.images'
        clean = [e(1, 'session', 0), e(2, 'image.request', 1, size=320, scrolling=1),
                 e(3, 'task.enqueue', 2, pool=pool, parent=1),
                 e(4, 'task.start', 2, pool=pool),
                 e(5, 'task.end', 2, pool=pool)]
        linked, = self.run_timeline(clean)['scroll_requests']
        self.assertEqual(linked['task'], 2)
        self.assertEqual(linked['queue_ms'], 1)
        zero_task = [{**row, 'request': 0} if row['request'] == 2 else row for row in clean]
        result = self.run_timeline(zero_task)
        request, = result['scroll_requests']
        self.assertIsNone(request['task'])
        self.assertIsNone(request['queue_ms'])
        self.assertFalse(request['task_ended'])
        self.assertIsNone(result['dropped'])
        malformed = [{**row, 'dropped': True} for row in clean]
        self.assertIsNone(self.run_timeline(malformed)['dropped'])
        self.assertEqual(self.run_timeline([*malformed, e(6, 'activity.pause', 0, dropped=0)])['dropped'], 0)


if __name__ == '__main__': unittest.main()
