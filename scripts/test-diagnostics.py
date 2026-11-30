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
        with tempfile.TemporaryDirectory() as d:
            p = pathlib.Path(d)/'events.jsonl'
            p.write_text('\n'.join(json.dumps(e) for e in reversed(events)))
            result = m.analyze([p, p])
            self.assertFalse(any(span['stage'] == 'viewer' for span in result['longest_spans']))
            return result['viewers']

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

if __name__ == '__main__': unittest.main()
