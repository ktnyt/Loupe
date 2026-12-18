#!/usr/bin/env python3
"""Summarize request timelines without treating bind as display completion."""
import argparse
import bisect
import collections
import json
import pathlib
import re


VIEWER_STEPS = ('viewer.start', 'viewer.decoded', 'viewer.bind', 'viewer.draw', 'viewer.frame_commit')
VIEWER_ENDS = ('failed', 'superseded', 'detached', 'stale', 'post_rejected', 'unavailable')
VIEWER_EVENTS = ('viewer.open', *VIEWER_STEPS, 'viewer.end')
VIEWER_STAGES = ('preview', 'original')
ADMISSION_EVENTS = ('repository.admission_start', 'repository.admission_end',
                    'repository.admission_bypass')
REPOSITORY_SPANS = {'repository.preview', 'repository.sourcePreview', 'raw.inspect',
                    'raw.extract', 'jpeg.source', 'preview.compact', 'bitmap.decode',
                    'cache.trim'}


IMAGE_POOLS = ('MainActivity.images', 'MainActivity.importedTiles')


def viewer_key(event):
    return event['ns'], event['seq']


def viewer_elapsed(start, end):
    return round((end['ns'] - start['ns']) / 1e6, 3) if start and end else None


def viewer_stage(rows, opened, invalid_open, replacement=None):
    by_step = collections.defaultdict(list)
    discarded_commit = False
    for event in rows:
        # A replacement bind invalidates the earlier bitmap even if its end record was lost.
        if (event['event'] == 'viewer.frame_commit' and replacement
                and viewer_key(event) >= viewer_key(replacement)):
            discarded_commit = True
            continue
        by_step[event['event']].append(event)
    invalid = invalid_open or any(len(items) > 1 for items in by_step.values())
    steps = [next(iter(by_step[step]), None) for step in VIEWER_STEPS]
    started, decoded, bound, drawn, committed = steps
    ended = next(iter(by_step['viewer.end']), None)
    superseded = discarded_commit and bound and not committed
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


def event_once(rows, name):
    matches = [e for e in rows if e['event'] == name]
    return matches[0] if len(matches) == 1 else None


def complete_spans(groups, conflicted):
    result = []
    for (session, request), rows in groups.items():
        if (session, request) in conflicted or type(request) is not int or request <= 0:
            continue
        names = {e['event'] for e in rows if e['event'].endswith('.start')
                 and not e['event'].startswith('viewer.')}
        first_span = len(result)
        for name in sorted(names):
            started = event_once(rows, name)
            ended = event_once(rows, name[:-6] + '.end')
            if not started or not ended or viewer_key(started) >= viewer_key(ended):
                continue
            parent = started.get('parent')
            pool = started.get('pool')
            span = dict(session=session, request=request, stage=name[:-6],
                        parent=parent if type(parent) is int and parent > 0 else None,
                        pool=pool if pool in ('MainActivity.actions', *IMAGE_POOLS)
                        and pool == ended.get('pool') else None,
                        start=viewer_key(started), end=viewer_key(ended),
                        ms=viewer_elapsed(started, ended))
            if name == 'task.start':
                queued = event_once(rows, 'task.enqueue')
                span['enqueue_to_start_ms'] = (
                    viewer_elapsed(queued, started)
                    if queued and pool is not None and pool == queued.get('pool')
                    and viewer_key(queued) < viewer_key(started) else None)
            result.append(span)
        waiting = event_once(rows, 'repository.lock_wait')
        acquired = event_once(rows, 'repository.lock_acquired')
        if waiting and acquired and viewer_key(waiting) < viewer_key(acquired):
            owners = [span for span in result[first_span:]
                      if span['stage'] in ('repository.preview', 'repository.sourcePreview')
                      and span['start'] < viewer_key(waiting) < viewer_key(acquired) < span['end']]
            result.append(dict(session=session, request=request, stage='lock',
                               parent=owners[0]['parent'] if len(owners) == 1 else None,
                               start=viewer_key(waiting), end=viewer_key(acquired),
                               ms=viewer_elapsed(waiting, acquired)))
    return result


def viewer_work(rows, all_starts, status, session, spans, attempts, boundaries, conflicted):
    unknown = dict(repository_spans=None, admission=None)
    start = event_once(rows, 'viewer.start')
    terminal = event_once(rows, 'viewer.decoded') or event_once(rows, 'viewer.end')
    if status == 'invalid' or not start or not terminal or viewer_key(start) >= viewer_key(terminal):
        return unknown
    task_id = start.get('parent')
    if type(task_id) is not int or task_id <= 0:
        return unknown
    task = spans.get(task_id)
    if not task or task['stage'] != 'task' or task['pool'] != 'MainActivity.actions':
        return unknown
    lower, terminal_key = viewer_key(start), viewer_key(terminal)
    next_start = min((viewer_key(e) for e in all_starts if viewer_key(e) > lower),
                     default=task['end'])
    upper = min(terminal_key, next_start)
    if not task['start'] < lower < upper < task['end'] or terminal_key >= task['end']:
        return unknown
    if (any(task['start'] < boundary < task['end'] for boundary in boundaries)
            or ('dropped' in start and 'dropped' in terminal
                and start['dropped'] != terminal['dropped'])):
        return unknown

    def ancestors(parent, child_start, child_end):
        seen = set()
        while parent is not None and parent not in seen:
            if parent == task_id:
                return task['start'] < child_start <= child_end < task['end']
            seen.add(parent)
            owner = spans.get(parent)
            if not owner or not lower < owner['start'] < child_start <= child_end < owner['end']:
                return False
            child_start, child_end = owner['start'], owner['end']
            parent = owner['parent']
        return False

    repository = [span for span in spans.values() if span and span['stage'] in REPOSITORY_SPANS
                  and lower < span['start'] < span['end'] < upper
                  and ancestors(span['parent'], span['start'], span['end'])]
    result = dict(repository_spans=repository or None, admission=None)
    expected = 'repository.preview' if start.get('stage') == 'preview' else 'repository.sourcePreview'
    if sum(span['stage'] == expected and span['parent'] == task_id for span in repository) > 1:
        return result
    candidates = []
    for group in attempts:
        first = next((e for e in group if e['event'] != 'repository.admission_end'), group[0])
        key = viewer_key(first)
        if lower < key < upper and ancestors(first.get('parent'), key, key):
            candidates.append(group)
    if len(candidates) != 1:
        return result
    attempt = candidates[0]
    if (session, attempt[0]['request']) in conflicted:
        return result
    bypass = event_once(attempt, 'repository.admission_bypass')
    if bypass and len(attempt) == 1:
        reason = bypass.get('reason')
        owner = spans.get(bypass.get('parent'))
        if bypass.get('lane') not in (None, 'viewer'):
            return result
        if ((reason == 'prepared_hit' and start.get('stage') == 'preview'
             and owner and owner['stage'] == 'repository.preview' and owner['parent'] == task_id)
                or (reason == 'imported_hit' and start.get('stage') == 'preview'
                    and bypass.get('parent') == task_id)
                or (reason == 'jpeg_full' and start.get('stage') == 'original'
                    and bypass.get('parent') == task_id)):
            result['admission'] = dict(status='bypassed', reason=reason, wait_ms=None)
        return result

    waiting = event_once(attempt, 'repository.admission_start')
    observed = event_once(attempt, 'repository.admission_end')
    if not waiting or not observed or len(attempt) != 2:
        return result
    parent = waiting.get('parent')
    owner = spans.get(parent)
    if (not owner or owner['stage'] != expected or owner['parent'] != task_id
            or observed.get('parent') != parent
            or not viewer_key(waiting) < viewer_key(observed)
            or not ancestors(parent, viewer_key(waiting), viewer_key(observed))):
        return result
    outcome, ns = observed.get('outcome'), observed.get('wait_ns')
    lane, reasons = waiting.get('lane'), observed.get('reason_bits')
    if (outcome not in ('acquired', 'cancelled', 'interrupted')
            or lane not in ('serial', 'viewer') or observed.get('lane') != lane
            or (lane == 'viewer' and (type(reasons) is not int or not 0 <= reasons <= 3))
            or type(ns) is not int or not 0 <= ns <= observed['ns'] - waiting['ns']):
        return result
    if viewer_key(observed) >= upper:
        # The main thread can end the viewer stage before the serial monitor is released.
        if (outcome == 'acquired' or terminal['event'] != 'viewer.end'
                or not terminal_key < viewer_key(observed) < next_start
                or type(start.get('dropped')) is not int
                or observed.get('dropped') != start['dropped']):
            return result
    result['admission'] = dict(status=outcome, lane=lane, wait_ms=round(ns / 1e6, 3))
    if lane == 'viewer':
        result['admission']['reason_bits'] = reasons
    return result


def viewers(groups, conflicted, spans):
    spans_by_session = collections.defaultdict(dict)
    attempts_by_session = collections.defaultdict(list)
    boundaries_by_session = collections.defaultdict(list)
    task_claims = collections.defaultdict(set)
    for span in spans:
        if span['stage'] in REPOSITORY_SPANS or span['stage'] == 'task':
            session, request = span['session'], span['request']
            same = spans_by_session[session]
            same[request] = span if request not in same else None
    for (session, request), events in groups.items():
        for event in events:
            parent = event.get('parent')
            if event['event'] == 'viewer.start' and type(parent) is int and parent > 0:
                task_claims[session, parent].add(request)
        admission = [e for e in events if e['event'] in ADMISSION_EVENTS]
        if admission:
            attempts_by_session[session].append(admission)
        boundaries_by_session[session].extend(viewer_key(e) for e in events if e['event'] == 'session')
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
        all_starts = [e for e in rows if e['event'] == 'viewer.start']
        for stage in VIEWER_STAGES:
            started = event_once(stage_rows[stage], 'viewer.start')
            parent = started.get('parent') if started else None
            work = dict(repository_spans=None, admission=None)
            if opened and type(parent) is int and task_claims[session, parent] == {request}:
                work = viewer_work(stage_rows[stage], all_starts, stages[stage]['status'], session,
                                   spans_by_session[session], attempts_by_session[session],
                                   boundaries_by_session[session], conflicted)
            stages[stage].update(work)
        first = min((v['open_to_frame_commit_ms'] for v in stages.values()
                     if v['open_to_frame_commit_ms'] is not None), default=None)
        result.append(dict(session=session, request=request, origin=None if invalid_open else origin,
                           open_status='invalid' if invalid_open else 'present' if opened else 'missing',
                           invalid_stage_events=sum(e['event'] != 'viewer.open'
                                                    and e.get('stage') not in VIEWER_STAGES for e in rows),
                           first_frame_commit_ms=first, **stages))
    return result


MAX_DIAGNOSTIC_INT = (1 << 63) - 1
MAX_GRID_INT = (1 << 31) - 1
RAW_SESSION = re.compile(r'[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}')


def scroll_number(value, minimum=0, maximum=MAX_DIAGNOSTIC_INT):
    return value if type(value) is int and minimum <= value <= maximum else None


def scroll_envelope(row):
    session = row['session']
    request = row['request']
    minimum = 1 if row['event'].startswith('scroll.') or row['event'] in (
        'thumbnail.call', 'thumbnail.discard', 'image.request',
        'task.enqueue', 'task.start', 'task.end') else 0
    return ((scroll_number(session, 1) is not None
             or (type(session) is str and RAW_SESSION.fullmatch(session) is not None))
            and scroll_number(row['ns']) is not None and scroll_number(row['seq'], 1) is not None
            and scroll_number(request, minimum) is not None)


def scroll_measurements(ordered, conflicted, window_ms):
    """Match only trace records from one recorder and one live view request."""
    ordered = [row for row in ordered if scroll_envelope(row)]
    groups = collections.defaultdict(list)
    session_starts = collections.defaultdict(list)
    for row in ordered:
        groups[row['session'], row['request']].append(row)
        if row['event'] == 'session':
            session_starts[row['session']].append(scalar_time(row, 'started_ns') or row['ns'])
    for starts in session_starts.values():
        starts.sort()

    def epoch(row):
        return row['session'], bisect.bisect_right(session_starts[row['session']], row['ns'])

    tails = {}
    drop_changes = collections.defaultdict(list)
    requests = collections.defaultdict(list)
    tasks_by_image = collections.defaultdict(set)
    provider_by_task = collections.defaultdict(list)
    grid_boundaries = collections.defaultdict(list)
    for row in ordered:
        session, request, ns, kind = row['session'], row['request'], row['ns'], row['event']
        recording = epoch(row)
        tails[recording] = ns
        count = scroll_number(row.get('dropped'))
        changes = drop_changes[recording]
        if count is not None and (not changes or count > changes[-1][1]):
            changes.append((ns, count))
        if kind == 'image.request' and scroll_number(row.get('scrolling'), 1, 1) is not None:
            requests[session, request].append(row)
        elif (kind == 'task.enqueue' and row.get('pool') in IMAGE_POOLS
              and scroll_number(row.get('parent'), 1) is not None):
            tasks_by_image[session, row['parent']].add(request)
        elif kind in ('thumbnail.call', 'thumbnail.discard') and scroll_number(row.get('task'), 1) is not None:
            provider_by_task[session, row['task']].append(row)
        elif kind == 'scroll.motion' and scalar_time(row, 'motion_ns') is not None:
            grid_boundaries[recording, request].append(row['motion_ns'])
        elif kind == 'scroll.stop' and scroll_number(row.get('grid'), 1) is not None:
            stopped = scalar_time(row, 'stop_ns')
            if stopped is not None:
                grid_boundaries[recording, row['grid']].append(stopped)

    for boundaries in grid_boundaries.values():
        boundaries.sort()

    def undropped(first, last):
        count = scroll_number(first.get('dropped'))
        return (count is not None and count == scroll_number(last.get('dropped'))
                and epoch(first) == epoch(last) and first['ns'] <= last['ns'])

    stops = []
    for key, rows in groups.items():
        session, stop = key
        starts = [row for row in rows if row['event'] == 'scroll.stop']
        if not starts:
            continue
        source = starts[0]
        stopped = scalar_time(source, 'stop_ns')
        recording = epoch(source)
        count = scroll_number(source.get('count'), 0, MAX_GRID_INT)
        grid = scroll_number(source.get('grid'), 1)
        surface = scroll_number(source.get('surface'), 1, 2)
        dropped = scroll_number(source.get('dropped'))
        members = [row for row in rows if row['event'] == 'scroll.cell']
        ends = [row for row in rows if row['event'] == 'scroll.end']
        positions = [row.get('position') for row in members]
        unique_requests = [row.get('image_request') for row in members if row.get('image_request')]
        valid = (key not in conflicted and len(starts) == 1 and len(ends) <= 1
                 and stopped is not None and grid is not None and surface is not None
                 and count == len(members)
                 and all(scroll_number(row.get('image_request')) is not None
                         and scroll_number(row.get('position'), 0, MAX_GRID_INT) is not None
                         and row['ns'] >= source['ns'] and epoch(row) == recording for row in members)
                 and len(positions) == len(set(positions))
                 and len(unique_requests) == len(set(unique_requests)))
        cutoff, truncated, gap, cells = None, False, None, []
        if valid:
            tail = tails[recording]
            latest = stopped + window_ms * 1_000_000
            boundary = latest
            if ends and epoch(ends[0]) == recording:
                end = scalar_time(ends[0], 'end_ns')
                if end is not None and end > stopped:
                    boundary = min(boundary, end)
            boundaries = grid_boundaries[recording, grid]
            following = bisect.bisect_right(boundaries, stopped)
            if following < len(boundaries):
                boundary = min(boundary, boundaries[following])
            cutoff = min(boundary, tail)
            truncated = tail < boundary
            if dropped is not None:
                for ns, total in drop_changes[recording]:
                    if total > dropped and ns <= cutoff:
                        gap = ns
                        break
            for member in sorted(members, key=lambda row: row['position']):
                request = member['image_request']
                image_key = session, request
                image = requests.get(image_key, [])
                state, timing = 'unobserved_request', None
                if (len(image) == 1 and image_key not in conflicted
                        and epoch(image[0]) == recording and image[0]['ns'] <= stopped):
                    trace = [row for row in groups[image_key] if epoch(row) == recording]
                    releases = [row for row in trace if row['event'] == 'scroll.release'
                                and row['ns'] <= cutoff
                                and (row['ns'] < source['ns'] or undropped(source, row))]
                    release = releases[0] if len(releases) == 1 else None
                    live_through = min(cutoff, release['ns']) if release else cutoff
                    draws = [row['ns'] for row in trace
                             if row['event'] == 'image.draw' and row.get('hardware') is True]
                    generic = [row['ns'] for row in trace if row['event'] == 'image.frame_commit']
                    commits = []
                    for row in trace:
                        if row['event'] != 'scroll.frame_commit':
                            continue
                        committed = scalar_time(row, 'commit_ns')
                        if (committed is None or not image[0]['ns'] <= committed < live_through
                                or (committed >= stopped and not undropped(source, row))
                                or not any(image[0]['ns'] <= draw <= committed for draw in draws)
                                or not any(committed <= commit <= row['ns'] for commit in generic)):
                            continue
                        commits.append(committed)
                    if releases and (release is None or release['ns'] < stopped):
                        state = 'unobserved_request'
                    elif len(commits) == 1:
                        first = commits[0]
                        state = 'already_committed' if first < stopped else 'committed_after_stop'
                        if first >= stopped:
                            timing = round((first - stopped) / 1e6, 3)
                    elif release and scroll_number(release.get('reason_code'), 1, 2) is not None:
                        state = 'replaced' if release['reason_code'] == 1 else 'detached'
                    else:
                        state = 'no_matching_commit'
                cells.append(dict(position=member['position'], request=request,
                                  state=state, stop_to_frame_commit_ms=timing))
        stops.append(dict(session=session, stop=stop, surface=surface,
                          generation=scroll_number(source.get('generation'), 0, MAX_GRID_INT),
                          stop_ns=stopped,
                          cutoff_ns=cutoff, snapshot_complete=valid, observation_gap=gap is not None,
                          observation_truncated=truncated, dropped=dropped, cells=cells))

    measurements = []
    for key, source in requests.items():
        session, request = key
        if key in conflicted or len(source) != 1:
            continue
        image = source[0]
        recording = epoch(image)
        rows = [row for row in groups[key] if epoch(row) == recording and row['ns'] >= image['ns']]
        tasks = tasks_by_image[key]
        task = next(iter(tasks)) if len(tasks) == 1 else None
        prepared_queue_ms = None
        if len(tasks) == 2:
            # A cache probe can hand the same image request back to the ordinary queue.
            by_pool = {}
            for candidate in tasks:
                candidate_key = session, candidate
                trace = [r for r in groups[candidate_key] if epoch(r) == recording]
                enqueue = event_once(trace, 'task.enqueue')
                if (candidate_key not in conflicted and enqueue and enqueue.get('parent') == request
                        and enqueue.get('pool') in IMAGE_POOLS):
                    by_pool[enqueue['pool']] = (candidate, enqueue, event_once(trace, 'task.start'))
            if len(by_pool) == 2:
                probe, probe_queued, probe_started = by_pool['MainActivity.importedTiles']
                ordinary, fallback, _ = by_pool['MainActivity.images']
                if (probe_started and probe_started.get('pool') == 'MainActivity.importedTiles'
                        and image['ns'] <= probe_queued['ns'] <= probe_started['ns'] <= fallback['ns']
                        and undropped(image, fallback)):
                    prepared_queue_ms = round((probe_started['ns'] - probe_queued['ns']) / 1e6, 3)
                    task = ordinary
        task_key = session, task
        task_rows = [row for row in groups.get(task_key, []) if epoch(row) == recording
                     and row.get('pool') in IMAGE_POOLS] if task_key not in conflicted else []
        queue = [row for row in task_rows if row['event'] == 'task.enqueue']
        starts = [row for row in task_rows if row['event'] == 'task.start']
        ends = [row for row in task_rows if row['event'] == 'task.end']
        queued = queue[0] if len(queue) == 1 and queue[0].get('parent') == request else None
        linked = (queued is not None and image['ns'] <= queued['ns']
                  and len(starts) <= 1 and len(ends) <= 1)
        started = starts[0] if linked and starts and queued['ns'] <= starts[0]['ns'] else None
        ended = ends[0] if started and ends and started['ns'] <= ends[0]['ns'] else None
        cancel = [row for row in rows if row['event'] == 'scroll.cancel']
        cancellation = cancel[0] if len(cancel) == 1 else None
        signalled = scalar_time(cancellation, 'signal_ns') if cancellation else None
        queue_removed = scroll_number(cancellation.get('queue_removed'), 0, 1) if cancellation else None
        calls = []
        late = [row['reason_code'] for row in rows if row['event'] == 'scroll.discard'
                and scroll_number(row.get('reason_code'), 1, 3) is not None]
        provider = [row for row in provider_by_task[task_key] if epoch(row) == recording
                    and (session, row['request']) not in conflicted and started
                    and started['ns'] <= row['ns'] and (not ended or row['ns'] <= ended['ns'])]
        provider_calls = collections.Counter(row['request'] for row in provider
                                              if row['event'] == 'thumbnail.call')
        for row in provider:
            if row['event'] == 'thumbnail.discard':
                late.append(4)
                continue
            call_start, call_end = scalar_time(row, 'started_ns'), scalar_time(row, 'ended_ns')
            outcome = scroll_number(row.get('outcome'), 1, 4)
            if (provider_calls[row['request']] == 1 and call_start is not None and call_end is not None
                    and started['ns'] <= call_start <= call_end and outcome is not None):
                overlap = None
                if type(signalled) is int:
                    overlap = call_start <= signalled < call_end
                calls.append(dict(started_ns=call_start, ended_ns=call_end,
                                  duration_ms=round((call_end - call_start) / 1e6, 3),
                                  outcome=outcome, cancellation_requested_during_call=overlap))
        exact_call_count = None
        if (not tasks and any(row['event'] == 'image.memory' and row.get('hit') is True
                              and undropped(image, row) for row in rows)):
            exact_call_count = 0
        elif (linked and queue_removed == 1 and started is None and signalled is not None
              and queued['ns'] <= signalled and undropped(image, cancellation)):
            exact_call_count = 0
        elif (calls and ended is not None and undropped(image, ended)
              and sum(provider_calls.values()) == len(calls)):
            exact_call_count = len(calls)
        measurements.append(dict(
            session=session, request=request, task=task if linked else None, request_ns=image['ns'],
            queue_ms=round((started['ns'] - queued['ns']) / 1e6, 3) if started else None,
            preparation_probe_queue_ms=prepared_queue_ms, task_ended=ended is not None,
            queue_removed=queue_removed, signal_ns=signalled,
            load_thumbnail_call_count=exact_call_count, load_thumbnail_calls=calls,
            observed_late_discards=late))
    return stops, measurements


def scalar_time(row, name):
    return scroll_number(row.get(name), 1, row['ns'])


def analyze(paths, scroll_window_ms=2000):
    events, malformed = {}, 0
    conflicted = set()
    for path in paths:
        for line in pathlib.Path(path).read_text().splitlines():
            try:
                e = json.loads(line)
                key = e['session'], e['seq']
                if (type(e['session']) not in (str, int) or type(e['seq']) is not int
                        or type(e['request']) is not int or type(e['event']) is not str
                        or type(e['ns']) not in (int, float) or not 0 <= e['ns'] <= MAX_DIAGNOSTIC_INT):
                    raise ValueError('invalid event envelope')
                # Summary rows have their own sequence space within the same process.
                if e['event'] in ('operation', 'transfer'):
                    continue
                prior = events.get(key)
                if prior is not None and prior != e:
                    for row in (prior, e):
                        if 'request' in row:
                            conflicted.add((row['session'], row['request']))
                events[key] = e
            except (ValueError, KeyError, TypeError):
                malformed += 1
    ordered = sorted(events.values(),
                     key=lambda e: (type(e['session']) is str, e['session'], e['ns'], e['seq']))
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
    complete = complete_spans(groups, conflicted)
    spans = [{key: span[key] for key in ('session', 'request', 'stage', 'ms')}
             for span in complete if span['stage'] == 'lock']
    for (session, request), es in groups.items():
        queue_ms = elapsed(es, 'task.enqueue', 'task.start')
        if queue_ms is not None:
            spans.append(dict(session=session, request=request, stage='queue', ms=queue_ms))
        for e in es:
            if (e['event'].endswith('.start') and e['event'] != 'task.start'
                    and not e['event'].startswith('viewer.')):
                ms = elapsed(es, e['event'], e['event'][:-6] + '.end')
                if ms is not None:
                    spans.append(dict(session=session, request=request, stage=e['event'][:-6], ms=ms))
    stops, requests = scroll_measurements(ordered, conflicted, scroll_window_ms)
    return dict(events=len(ordered), malformed_lines=malformed,
                scroll_stops=stops, scroll_requests=requests,
                dropped=max((count for e in ordered
                             if (count := scroll_number(e.get('dropped'))) is not None), default=None),
                images=rows, viewers=viewers(groups, conflicted, complete), spans=complete,
                longest_spans=sorted(spans, key=lambda s: s['ms'], reverse=True)[:30])

if __name__ == '__main__':
    p = argparse.ArgumentParser()
    p.add_argument('files', nargs='+')
    p.add_argument('--scroll-window-ms', type=int, default=2000)
    args = p.parse_args()
    if args.scroll_window_ms <= 0:
        p.error('--scroll-window-ms must be positive')
    print(json.dumps(analyze(args.files, args.scroll_window_ms), ensure_ascii=False, indent=2))
