#!/usr/bin/env python3
"""Summarize request timelines without treating bind as display completion."""
import argparse
import collections
import json
import pathlib


VIEWER_STEPS = ('viewer.start', 'viewer.decoded', 'viewer.bind', 'viewer.draw', 'viewer.frame_commit')
VIEWER_ENDS = ('failed', 'superseded', 'detached', 'stale', 'post_rejected', 'unavailable')
VIEWER_EVENTS = ('viewer.open', *VIEWER_STEPS, 'viewer.end')
VIEWER_STAGES = ('preview', 'original')


def viewer_key(event):
    return event['ns'], event['seq']


def viewer_elapsed(start, end):
    return round((end['ns'] - start['ns']) / 1e6, 3) if start and end else None


def viewer_stage(rows, opened, invalid_open, replacement=None):
    by_step = collections.defaultdict(list)
    for event in rows:
        # A replacement bind invalidates the earlier bitmap even if its end record was lost.
        if (event['event'] == 'viewer.frame_commit' and replacement
                and viewer_key(event) >= viewer_key(replacement)):
            continue
        by_step[event['event']].append(event)
    invalid = invalid_open or any(len(items) > 1 for items in by_step.values())
    steps = [next(iter(by_step[step]), None) for step in VIEWER_STEPS]
    started, decoded, bound, drawn, committed = steps
    ended = next(iter(by_step['viewer.end']), None)
    superseded = (replacement and bound and not committed and not ended
                  and viewer_key(bound) < viewer_key(replacement))
    present = [event for event in [opened, *steps, ended] if event is not None]
    invalid |= any(viewer_key(a) >= viewer_key(b) for a, b in zip(present, present[1:]))
    invalid |= bool(replacement and any(event and viewer_key(event) >= viewer_key(replacement)
                                       for event in (bound, drawn)))
    invalid |= bool(committed and ended)
    invalid |= bool(ended and ended.get('reason') not in VIEWER_ENDS)
    invalid |= bool(drawn and type(drawn.get('hardware')) is not bool)
    invalid |= bool(committed and drawn and drawn.get('hardware') is not True)
    dimensions = ('width', 'height', 'allocation_bytes')
    invalid |= bool(decoded and any(type(decoded.get(k)) is not int or decoded[k] <= 0
                                    for k in dimensions))
    complete = bool(opened and not invalid and all(steps))
    status = ('invalid' if invalid else 'committed' if complete else
              ended['reason'] if opened and ended else 'superseded' if superseded else 'missing')
    return dict(status=status,
                start_to_decode_ms=None if invalid else viewer_elapsed(started, decoded),
                open_to_bind_ms=None if invalid else viewer_elapsed(opened, bound),
                open_to_draw_ms=None if invalid else viewer_elapsed(opened, drawn),
                open_to_frame_commit_ms=viewer_elapsed(opened, committed) if complete else None,
                **{k: decoded[k] if decoded and not invalid else None for k in dimensions})


def viewers(groups, conflicted):
    result = []
    for (session, request), events in groups.items():
        rows = [e for e in events if e['event'] in VIEWER_EVENTS]
        if not rows:
            continue
        opens = [e for e in rows if e['event'] == 'viewer.open']
        opened = opens[0] if len(opens) == 1 else None
        origin = opened.get('origin') if opened else None
        invalid_open = (len(opens) > 1 or (opened is not None and origin not in ('grid', 'other'))
                        or (session, request) in conflicted)
        stage_rows = {stage: [e for e in rows if e['event'] != 'viewer.open'
                              and e.get('stage') == stage] for stage in VIEWER_STAGES}
        replacement = next((e for e in stage_rows['original'] if e['event'] == 'viewer.bind'
                            and opened and viewer_key(opened) < viewer_key(e)), None)
        stages = {'preview': viewer_stage(stage_rows['preview'], opened, invalid_open, replacement),
                  'original': viewer_stage(stage_rows['original'], opened, invalid_open)}
        first = min((v['open_to_frame_commit_ms'] for v in stages.values()
                     if v['open_to_frame_commit_ms'] is not None), default=None)
        result.append(dict(session=session, request=request, origin=None if invalid_open else origin,
                           open_status='invalid' if invalid_open else 'present' if opened else 'missing',
                           invalid_stage_events=sum(e['event'] != 'viewer.open'
                                                    and e.get('stage') not in VIEWER_STAGES for e in rows),
                           first_frame_commit_ms=first, **stages))
    return result


def analyze(paths):
    events, malformed = {}, 0
    conflicted = set()
    for path in paths:
        for line in pathlib.Path(path).read_text().splitlines():
            try:
                e = json.loads(line)
                key = e['session'], e['seq']
                prior = events.get(key)
                if prior is not None and prior != e:
                    for row in (prior, e):
                        if row.get('event') in VIEWER_EVENTS:
                            conflicted.add((row['session'], row['request']))
                events[key] = e
            except (ValueError, KeyError):
                malformed += 1
    ordered = sorted(events.values(), key=lambda e: (e['session'], e['ns'], e['seq']))
    groups = collections.defaultdict(list)
    for e in ordered:
        groups[e['session'], e['request']].append(e)
    def elapsed(rows, start, end):
        first = next((e['ns'] for e in rows if e['event'] == start), None)
        last = next((e['ns'] for e in rows if e['event'] == end), None)
        return round((last - first) / 1e6, 3) if first is not None and last is not None else None
    rows = []
    for (session, request), es in groups.items():
        source = next((e for e in es if e['event'] == 'image.request' and e['size'] == 1600), None)
        if source is None:
            continue
        burst = groups.get((session, source['burst']), [])
        opened = next((e for e in burst if e['event'] == 'burst.open'), None)
        committed = next((e for e in es if e['event'] == 'image.frame_commit'), None)
        # Only the first hero request after open is tap-to-first-frame.
        first = min((e['ns'] for e in ordered if e['session'] == session
                     and e['event'] == 'image.request' and e.get('burst') == source['burst']
                     and e.get('size') == 1600), default=None)
        rows.append(dict(session=session, request=request, count=opened.get('count') if opened else None,
                         format=source['format'], memory_hit=next((e['hit'] for e in es if e['event'] == 'image.memory'), None),
                         bind_ms=elapsed(es, 'image.request', 'image.bind'),
                         draw_ms=elapsed(es, 'image.request', 'image.draw'),
                         frame_commit_ms=elapsed(es, 'image.request', 'image.frame_commit'),
                         tap_to_first_frame_ms=round((committed['ns']-opened['ns'])/1e6, 3)
                         if committed and opened and source['ns'] == first else None,
                         failed=any(e['event'] == 'image.fail' for e in es),
                         discarded=any(e['event'] == 'image.discard' for e in es)))
    spans = []
    for (session, request), es in groups.items():
        for start, end, name in [('task.enqueue', 'task.start', 'queue'),
                                  ('repository.lock_wait', 'repository.lock_acquired', 'lock')]:
            ms = elapsed(es, start, end)
            if ms is not None:
                spans.append(dict(session=session, request=request, stage=name, ms=ms))
        for e in es:
            if (e['event'].endswith('.start') and e['event'] != 'task.start'
                    and not e['event'].startswith('viewer.')):
                ms = elapsed(es, e['event'], e['event'][:-6] + '.end')
                if ms is not None:
                    spans.append(dict(session=session, request=request, stage=e['event'][:-6], ms=ms))
    return dict(events=len(ordered), malformed_lines=malformed,
                dropped=max((e.get('dropped', 0) for e in ordered), default=0),
                images=rows, viewers=viewers(groups, conflicted),
                longest_spans=sorted(spans, key=lambda s: s['ms'], reverse=True)[:30])

if __name__ == '__main__':
    p = argparse.ArgumentParser()
    p.add_argument('files', nargs='+')
    args = p.parse_args()
    print(json.dumps(analyze(args.files), ensure_ascii=False, indent=2))
