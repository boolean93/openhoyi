#!/usr/bin/env bash
set -Eeuo pipefail
# M5 real-Activity evidence only, in its independently guarded disposable CI emulator.
[[ "${GITHUB_ACTIONS:-}" == true ]] || { echo 'Extraction/history visual captures require GitHub CI' >&2; exit 1; }
[[ "$(adb shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]] || { echo 'Disposable emulator required' >&2; exit 1; }
package=io.openhoyi.mobile.mock
source_sha=$(git rev-parse HEAD)
source_dirty=false
[[ -z "$(git status --porcelain)" ]] || source_dirty=true
output_dir="$PWD/build/task-first-evidence/extraction-history-visual-migration"
mkdir -p "$output_dir"
apk_sha=$(python3 - <<'PY'
import hashlib
from pathlib import Path
print(hashlib.sha256(Path('mobile/build/outputs/apk/mock/mobile-mock.apk').read_bytes()).hexdigest())
PY
)
# Snapshot key presence AND value. `settings get` prints null for absence and cannot prove presence.
python3 - "$output_dir/font-scale-before.json" <<'FONT_BEFORE_PY'
import json, subprocess, sys
from pathlib import Path
result=subprocess.run(['adb','shell','settings','list','system'],capture_output=True,text=True,timeout=10,check=True)
entries=[line[len('font_scale='):] for line in result.stdout.replace('\r\n','\n').splitlines() if line.startswith('font_scale=')]
assert len(entries)<=1, 'Ambiguous font_scale snapshot'
Path(sys.argv[1]).write_text(json.dumps({'present':bool(entries),'value':entries[0] if entries else None},indent=2)+'\n')
FONT_BEFORE_PY
collect() {
  local exit_status=$1
  if (( exit_status != 0 )); then
    mkdir -p "$output_dir/raw-device" || true
    adb pull "/sdcard/Android/data/$package/files/extraction-history-visual-migration/$source_sha" "$output_dir/raw-device/" || true
  fi
  adb logcat -d -s AndroidRuntime:E > "$output_dir/runtime-errors.txt" || true
  adb shell dumpsys activity activities > "$output_dir/activities.txt" || true
  adb shell am get-config > "$output_dir/font-scale-global-config-before-restore.txt" || true
  adb shell am force-stop "$package" || true
  # Restore only this key, preserving absence; never put the literal "null" for an absent setting.
  if ! python3 - "$output_dir/font-scale-before.json" "$output_dir/font-scale-restore.json" "$exit_status" <<'FONT_RESTORE_PY'
import json, subprocess, sys, traceback
from pathlib import Path
before=json.loads(Path(sys.argv[1]).read_text())
proof={'before':before,'originalExitStatus':int(sys.argv[3])}
try:
    command=['adb','shell','settings']+(['put','system','font_scale',before['value']] if before['present'] else ['delete','system','font_scale'])
    proof['restoreOperation']='put_original_value' if before['present'] else 'delete_originally_absent_key'
    restored=subprocess.run(command,capture_output=True,text=True,timeout=10,check=True)
    proof['restoreReturnCode']=restored.returncode
    result=subprocess.run(['adb','shell','settings','list','system'],capture_output=True,text=True,timeout=10,check=True)
    entries=[line[len('font_scale='):] for line in result.stdout.replace('\r\n','\n').splitlines() if line.startswith('font_scale=')]
    assert len(entries)<=1, 'Ambiguous restored font_scale'
    after={'present':bool(entries),'value':entries[0] if entries else None}
    proof['after']=after
    assert after==before, 'font_scale presence/value not restored'
    proof['status']='PASS_SETTING_RESTORE_ONLY'
except Exception:
    proof['status']='FAIL'; proof['failure']=traceback.format_exc()
    raise
finally:
    Path(sys.argv[2]).write_text(json.dumps(proof,indent=2)+'\n')
FONT_RESTORE_PY
  then
    # Cleanup failure can fail a previously successful run, but cannot replace its original nonzero failure.
    if (( exit_status == 0 )); then exit_status=1; fi
  fi
  adb shell am get-config > "$output_dir/font-scale-global-config-after-restore.txt" || true
  return "$exit_status"
}
trap 'collect "$?"' EXIT
adb shell wm size 2560x1600
adb shell wm density 360
adb shell settings put system accelerometer_rotation 0
adb shell settings put system user_rotation 0
# APKs were built by the workflow. Installation is confined to this guarded emulator.
adb install -r mobile/build/outputs/apk/mock/mobile-mock.apk
adb install -r mobile/build/outputs/apk/androidTest/mock/mobile-mock-androidTest.apk
for product_theme in light dark; do
  if [[ "$product_theme" == dark ]]; then adb shell cmd uimode night yes; else adb shell cmd uimode night no; fi
  # End with four real 1.0 pages; this removes delete's explicit 1.3 -> default-1.0 transition,
  # not a persistence-queue ACK. Strict key presence/value restoration below remains mandatory.
  for font_scale in 1.3 1.0; do
    adb shell settings put system font_scale "$font_scale"
    for extraction_history_page in extraction history history-detail comparison; do
      adb shell am force-stop "$package"
      python3 - "$output_dir/$product_theme-$font_scale-$extraction_history_page-result.txt" "$source_sha" "$source_dirty" "$apk_sha" "$product_theme" "$font_scale" "$extraction_history_page" <<'RUN_PY'
from pathlib import Path
import json, os, subprocess, sys
result_path, source, dirty, apk, theme, scale, page = sys.argv[1:]
def fresh_process_absent(probe):
    # Exact remote marker proves pidof actually ran. Unknown status, output, stderr or transport failure is not absence.
    return probe.returncode == 0 and probe.stdout.replace('\r\n','\n') == 'FRESH_PIDOF_STATUS=1\nFRESH_PIDOF_OUTPUT=\n' and probe.stderr == ''
probe = subprocess.run(['adb','shell','sh'], input=r"""
command -v pidof >/dev/null 2>&1 || exit 70
fresh_process_pid_output=$(pidof io.openhoyi.mobile.mock 2>&1)
fresh_process_pid_status=$?
printf 'FRESH_PIDOF_STATUS=%s\n' "$fresh_process_pid_status"
printf 'FRESH_PIDOF_OUTPUT=%s\n' "$fresh_process_pid_output"
""", stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, timeout=10)
verified = fresh_process_absent(probe)
Path(result_path).with_suffix('.fresh-process.json').write_text(json.dumps({
    'remoteCommand':'pidof io.openhoyi.mobile.mock', 'adbReturnCode':probe.returncode,
    'stdout':probe.stdout, 'stderr':probe.stderr, 'freshProcessVerified':verified,
    'policy':'exact_completed_remote_pidof_exit1_empty_output_only; all_unknowns_fail_closed'},indent=2)+'\n')
if not verified:
    raise SystemExit('Fresh-process guard failed or unknown; no fixture delegate installed')
references={
 'extraction':('extraction-four-series-v3.png','dab980016ff32a5134e1d6ac767c0afad7b2edc1aed741dbac8e5c7e5f9741f2'),
 'history':('history-list-v3.png','f3b9d375ed73a445f9a00752c7a213ca79b1f8c69b7ac327af03062881384283'),
 'history-detail':('history-detail-v2.png','7eaaee545d1cf6b13402d210e49b71453d26f6aef47c6a4a876e9875574f5a6d'),
 'comparison':('brew-comparison-v1.png','7c7f43ebf4ce7508ab302c2aef75753e930dbde196c33b799e2d95c1d6832269')}
import hashlib
reference_name,reference_sha=references[page]
assert hashlib.sha256((Path('docs/research/task-first-ui-concepts')/reference_name).read_bytes()).hexdigest()==reference_sha
command = ['adb','shell','am','instrument','-w']
for key,value in {'extractionHistoryVisualMigration':'true','disposableCiEmulator':'true','freshProcessVerified':'true',
    'extractionHistoryPage':page,'referencePngSha256':reference_sha,'sourceSha':source,'headSha':os.environ.get('PRODUCT_PR_HEAD_SHA',source),
    'sourceDirty':dirty,'apkSha':apk,'sampleTheme':theme,'expectedFontScale':scale,
    'ciRun':os.environ['GITHUB_RUN_ID'],'ciJob':os.environ['GITHUB_JOB']}.items():
    command += ['-e',key,value]
command += ['io.openhoyi.mobile.mock.test/io.openhoyi.mobile.BrewAudioInstrumentation']
with Path(result_path).open('w') as capture:
    result = subprocess.run(command, stdout=capture, stderr=subprocess.STDOUT, timeout=600)
text = Path(result_path).read_text()
if result.returncode or 'EXTRACTION_HISTORY_VISUAL_MIGRATION_CAPTURED fixtures=1 realActivities=true visualAcceptance=ASTRA_PENDING noBle=true isolationVerified=true' not in text:
    print(text)
    raise SystemExit('Real product capture failed; partial evidence retained, no automatic reset/retry')
RUN_PY
    done
  done
done
adb pull "/sdcard/Android/data/$package/files/extraction-history-visual-migration/$source_sha" "$output_dir/"
python3 - "$output_dir/$source_sha" <<'VERIFY_PY'
from pathlib import Path
import hashlib, json, re, struct, sys
from scripts.extraction_case_refs import iter_extraction_cases
root = Path(sys.argv[1])
sha = lambda p: hashlib.sha256(p.read_bytes()).hexdigest()
manifests = sorted(root.glob('*/*/manifest.json'))
assert len(manifests)==16, f'Expected 16 real Activity configurations, got {len(manifests)}'
seen=set()
comparison_metrics=['PRESSURE','WATER','TEMPERATURE','WEIGHT','YIELD']
special_captures=0
extraction_special_captures=0
extraction_special_names=['STARTING','STOP_REQUESTED','UNKNOWN_live','no_scale','stale_scale',
    'no_service_ready','manual','historical_reference_toggle','missing_samples',
    'water_reset','sample_gap','journal_unavailable']
extraction_scenario_ids={
    'STARTING':'m5-extraction-starting','STOP_REQUESTED':'m5-extraction-stop-requested',
    'UNKNOWN_live':'m5-extraction-unknown-live','no_scale':'m5-extraction-no-scale',
    'stale_scale':'m5-extraction-stale-scale','no_service_ready':'m5-extraction-no-service-ready',
    'manual':'m5-extraction-manual','historical_reference_toggle':'m5-extraction-historical-reference-toggle',
    'missing_samples':'m5-extraction-missing-samples','water_reset':'m5-extraction-water-reset',
    'sample_gap':'m5-extraction-sample-gap','journal_unavailable':'m5-extraction-journal-unavailable'}
assert list(extraction_scenario_ids)==extraction_special_names
assert len(set(extraction_scenario_ids.values()))==12
assert all(re.fullmatch(r'[A-Za-z0-9-]{1,64}',value) for value in extraction_scenario_ids.values())
expected_specials={'missing-samples':'m5-history-extra-38','no-notes':'m5-history-extra-6',
    'unknown-observation':'m5-history-extra-7','sample-gap':'m5-history-extra-8','water-reset':'m5-history-extra-9'}
def require_proof(path):
    assert path.is_file(),('Missing expected protocol2 proof',str(path))
    proof=json.loads(path.read_text())
    assert proof['protocolVersion']==2 and proof['accepted'] and proof['timeoutMs']==5000,path
    assert proof['windowLayerMatch'] and proof['displayStable'],path
    attempt=proof['attempts'][proof['acceptedAttempt']-1]
    assert attempt['accepted'] and attempt['withinMatchingBudget'] and attempt['geometryUnchanged'] and attempt['windowReadyAtBothEnds'],path
    assert attempt['windowDomainColorSpacesEqual'] and attempt['displayDomainColorSpacesEqual'],path
    completed=[x for x in attempt['budget'] if x['stage']=='comparison_complete']
    assert len(completed)==1 and completed[0]['elapsedMs']<=5000 and completed[0]['remainingMs']>=0,path
    for key in ('S1_W1','S1_W2','S1_S2','D1_D2_app'):
        assert attempt[key]['count']==0,(path,key)
    return proof

def validate_same_frame_values(geometry, typography, pairs, before, after):
    assert geometry==before==after, 'Accepted before/after target differs from saved geometry'
    assert geometry['typographyEvidence']==typography, 'Typography is not accepted-target typography'
    assert geometry['baselinePairs']==pairs, 'Baseline file is not accepted-target baseline data'
    assert geometry['baselinePairCount']==len(pairs)
    ids=geometry['baselinePairIds']
    assert ids==[pair['semanticId'] for pair in pairs] and len(ids)==len(set(ids))
    views={}
    for view in typography['views']:
        tag=view.get('tag')
        if tag and (tag.endswith('/number') or tag.endswith('/unit')):
            assert tag not in views, ('Duplicate typography tag',tag)
            views[tag]=view
    expected=[tag[:-len('/number')] for tag in views if tag.endswith('/number') and tag[:-len('/number')]+'/unit' in views]
    assert set(ids)==set(expected), ('Visible number/unit pair missing',ids,expected)
    for pair in pairs:
        prefix=pair['semanticId']
        for role in ('number','unit'):
            item=pair[role]; view=views[prefix+'/'+role]
            assert type(item['identity']) is int and item['identity']>0
            assert item['present'] is True and item['text']==view['text']
            assert item['attached'] is True and item['isShown'] is True
            assert item['layoutPresent'] is True and item['viewLayoutRequested'] is False
            assert item['valid'] is True and item['invalidReason'] is None
            assert type(item['localBaselinePx']) is int and item['localBaselinePx']>=0
            assert len(item['originOnScreenPx'])==2 and all(type(x) is int for x in item['originOnScreenPx'])
            assert type(item['screenBaselinePx']) is int
            assert item['originOnScreenPx'][1]+item['localBaselinePx']==item['screenBaselinePx']
            layout=view['actualLayout']
            assert layout['viewOriginOnScreenPx']==item['originOnScreenPx']
            assert layout['viewAttachedToWindow'] is True and layout['viewLayoutRequested'] is False
            assert layout['displayedLayoutConfirmed'] is True and layout['status']=='actual_layout_api'
            assert view['baselinePx']==item['localBaselinePx']
            assert pair[role+'BaselineOnScreenPx']==item['screenBaselinePx']
        assert pair['numberBaselineOnScreenPx']==pair['unitBaselineOnScreenPx'], ('Exact baseline mismatch',prefix,pair)
        assert pair['status']=='PASS_EXACT_BASELINE_ONLY', ('Missing exact baseline result',prefix)

def require_same_frame_capture(folder, proof):
    assert proof['captureWindowKind']=='ACTIVITY',folder
    geometry=json.loads((folder/'geometry.json').read_text())
    typography_files=list(folder.glob('*Activity-typography.json'))
    assert len(typography_files)==1, ('Missing or duplicate Activity typography',folder)
    typography=json.loads(typography_files[0].read_text())
    pairs=json.loads((folder/'baseline-alignment.json').read_text())
    attempt=proof['attempts'][proof['acceptedAttempt']-1]
    validate_same_frame_values(geometry,typography,pairs,
        attempt['geometryBefore']['target'],attempt['geometryAfter']['target'])

def require_extraction_plot(folder):
    frame=require_proof(folder/'window-frame-sync.json')
    evidence=json.loads((folder/'extraction-plot-budget.json').read_text())
    assert evidence['frameSync']==frame
    assert evidence['plotView']['screenMappingVerified']
    assert evidence['actualPlotHeightDp']>=96 and evidence['visiblePlotHeightDp']>=96,(folder,evidence)
    assert evidence['axisInk'] and all(x['completeInVisiblePlotView'] for x in evidence['axisInk'])
    geometry=json.loads((folder/'geometry.json').read_text())
    chart=next(x for x in geometry['charts'] if x['class']=='ExtractionOverlayView')
    plots=[x['boundsPx'] for x in chart['canvasEvidence'] if x['operation']=='plot']
    assert len(plots)==1 and abs((plots[0][3]-plots[0][1])/(geometry['densityDpi']/160)-evidence['actualPlotHeightDp'])<0.01
    return evidence

def require_reference_tools_route(folder,route,index=None,eligible_count=None):
    menu=route['menu']
    assert menu['schema']=='ACTUAL_REFERENCE_TOOLS_ROUTE_V1'
    assert menu['sourceEnabled'] and menu['entryEnabled'] and menu['noHiddenSourceClick']
    assert menu['sourceText']==menu['entryText'] and menu['entryText']
    assert menu['entry']['semanticId']=='product/extraction/tool/reference-choice' and menu['entry']['complete']
    require_text_layout(menu['entry'])
    assert menu['density']>0 and min(menu['entryWidthPx'],menu['entryHeightPx'])>=48*menu['density']
    for key in ('windowIdentity','decorIdentity','tokenIdentity','ownerActivityIdentity','sourceIdentity'):assert menu[key]>0
    assert route['ownerActivityIdentity']==menu['ownerActivityIdentity'] and route['toolsDismissedByProduct']
    assert route['chooserWindowIdentity']>0 and route['chooserWindowIdentity']!=menu['windowIdentity']
    assert route['chooserDecorIdentity']>0 and route['chooserDecorIdentity']!=menu['decorIdentity'] and route['chooserTokenIdentity']>0
    relative=Path(route['menuProofPath']);assert not relative.is_absolute() and '..' not in relative.parts
    proof_file=folder/relative
    assert require_proof(proof_file)==route['menuFrameSync']
    assert json.loads((proof_file.parent/'geometry.json').read_text())==menu
    frame=route['menuFrameSync']
    assert frame['captureWindowKind']=='EXPLICIT_WINDOW' and frame['mappingMode']=='MEASURED_WINDOW_BUFFER_TRANSLATION'
    attempt=frame['attempts'][frame['acceptedAttempt']-1]
    assert menu==attempt['geometryBefore']['target']==attempt['geometryAfter']['target']
    assert abs(menu['density']-json.loads((folder/'geometry.json').read_text())['densityDpi']/160)<0.001
    if index is not None:
        assert route['index']==index and route['expectedEligibleCount']==eligible_count
        assert route['listCount']==eligible_count+1 and 0<=index<route['listCount']
        assert len(route['itemLabels'])==route['listCount'] and all(route['itemLabels'])
        assert route['itemLabels'][0]==route['offLabel'] and route['offLabel']
        assert route['selectedRow']['complete'];require_text_layout(route['selectedRow'])
        assert route['density']==menu['density'] and min(route['selectedRowWidthPx'],route['selectedRowHeightPx'])>=48*route['density']
    return menu


def require_chart_header(folder,metrics,caption=False,action='stop'):
    reach=json.loads((folder/'chart-header-reachability.json').read_text())
    location=reach['explanationLocation'];assert location in ('header','overview')
    expected=[f'legend-{name}' for name in metrics]+(['explanation'] if location=='header' else [])+(['reference-caption'] if caption else [])
    assert reach['explanationVisibility']==(0 if location=='header' else 8)
    assert reach['completed'] and reach['targetKeys']==expected
    assert [x['semanticKey'] for x in reach['initialTargets']]==expected
    assert [x['semanticKey'] for x in reach['reached']]==expected
    assert reach['initialScrollPx']==reach['restoredScrollPx'] and reach['exactScrollRestored']
    state=reach['initialState']
    assert reach['restoredState']==state
    assert state['chartTraceIdentity']==state['traceIdentity']
    assert state['fixedAction']['semanticId']==f'product/extraction/{action}'
    fixed=state['fixedAction']
    assert (fixed['startVisibility']==0)==(action=='start')
    assert (fixed['stopVisibility']==0)==(action=='stop')
    assert {fixed['startVisibility'],fixed['stopVisibility']}=={0,8}
    for key in ('serviceIdentity','chartIdentity','headerIdentity','supportScrollIdentity','supportScrollPx',
        'shotState','manualShotActive','traceIdentity','curveId','ownerPoints','chartPoints','chartReference',
        'referenceId','referenceCurveId','journalExport','journalResultFailed','fixedAction'):
        assert key in state,(folder,key)
    assert len(state['supportScrollPx'])==2 and all(isinstance(x,int) for x in state['supportScrollPx'])
    def fixed_geometry(phase):
        geometry=json.loads((phase/'geometry.json').read_text())
        matches=[x for x in geometry['nodes'] if x.get('semanticId')==fixed['semanticId']]
        assert len(matches)==1 and matches[0]['rectPx']==fixed['rectPx']
        assert matches[0]['complete']
    require_extraction_plot(folder)
    fixed_geometry(folder)
    density=json.loads((folder/'geometry.json').read_text())['densityDpi']/160
    for initial,reached in zip(reach['initialTargets'],reach['reached']):
        assert initial['identity']==reached['identity']
        if initial['semanticKey'].startswith('legend-'):
            for item in (initial,reached):
                assert item['minimumTouchDp']==48 and abs(item['density']-density)<0.001
                assert item['touchWidthPx']>=48*density and item['touchHeightPx']>=48*density
        phase=folder/'states'/f"chart-header-{reached['semanticKey']}-reachable"
        require_extraction_plot(phase)
        fixed_geometry(phase)
        assert reached['frameSync']==json.loads((phase/'window-frame-sync.json').read_text())
        assert reached['state']==state
        require_text_layout(reached['layout'])
    require_extraction_plot(folder/'states/chart-header-restored')
    fixed_geometry(folder/'states/chart-header-restored')
    if location=='overview':
        overview=reach['overview'];assert reach['explanationText'] in overview['text']
        require_overview_proof(folder,overview,state)
    else:assert reach['overview'] is None
    return reach

def require_dialog_state(folder,relative,state):
    path=folder/relative
    assert relative.startswith('states/extraction-') and '..' not in Path(relative).parts
    proof=require_proof(path);assert proof['captureWindowKind']=='EXPLICIT_WINDOW'
    assert proof['mappingMode']=='MEASURED_WINDOW_BUFFER_TRANSLATION'
    observed=json.loads((path.parent/'geometry.json').read_text())
    attempt=proof['attempts'][proof['acceptedAttempt']-1]
    assert observed==attempt['geometryBefore']['target']==attempt['geometryAfter']['target']
    assert observed['ownerState']==state
    return observed

def require_overview_proof(folder,overview,state):
    assert overview['scrollRestored'] and overview['chartExplanation'] in overview['text']
    count=overview['lineCount'];assert count>0 and overview['coveredLines']==list(range(count))
    covered=set();offsets=None
    for page in overview['pages']:
        observed=require_dialog_state(folder,page['proof'],state)['overview']
        assert {key:value for key,value in page.items() if key!='proof'}==observed
        assert page['text']==overview['text'] and page['chartExplanation']==overview['chartExplanation'] and page['lineCount']==count and len(page['rows'])==count
        current=[(r['start'],r['end']) for r in page['rows']]
        if offsets is None:offsets=current
        assert current==offsets and current[0][0]==0 and current[-1][1]==len(overview['text'].encode('utf-16-le'))//2
        assert all(a[1]==b[0] for a,b in zip(current,current[1:]))
        assert [r['line'] for r in page['rows']]==list(range(count))
        left,top,right,bottom=page['viewport']
        for row in page['rows']:
            if row['complete']:
                l,t,r,b=row['rectPx'];assert left<=l<=r<=right and top<=t<b<=bottom and row['ellipsisCount']==0
                covered.add(row['line'])
    assert covered==set(range(count))

def require_tools_report(folder, filename, name, expected):
    reach=json.loads((folder/filename).read_text())
    assert reach['schema']=='ACTUAL_CHART_TOOLS_DIALOG_V1' and reach['completed'] and reach['case']==name
    assert reach['noMachineToolClicks'] and reach['sourceToolCount']==7
    assert reach['targetKeys']==expected and [x['semanticKey'] for x in reach['reached']]==expected
    assert reach['initialState']==reach['restoredState'] and reach['exactScrollRestored']
    assert reach['initialScrollPx']==reach['restoredScrollPx']
    state=reach['initialState']; source=state['sourceTools'];menu=reach['menuStates']
    keys=['choose-curve','connect-devices','choose-beans','reference-choice','overview','prepare','cancel-prepare']
    assert [x['semanticKey'] for x in source]==[x['semanticKey'] for x in menu]==keys
    assert [x['semanticKey'] for x in source if x['semanticVisible']]==expected
    assert [x['semanticKey'] for x in menu if x['shown']]==expected
    for original,copy in zip(source,menu):
        assert copy['sourceIdentity']==original['identity'] and copy['menuIdentity']!=original['identity']
        assert copy['text']==original['text'] and copy['enabled']==original['enabled']
        assert copy['shown']==original['semanticVisible']
        if original['semanticKey']!='choose-curve':
            assert original['enabled']==(original['semanticKey'] not in ('prepare','cancel-prepare') and
                not (name=='manual' and original['semanticKey']=='reference-choice'))
    assert state['headerIdentity']>0 and len(state['headerScrollPx'])==2 and len(state['plotRectPx'])==4
    assert state['chartTraceIdentity']==state['traceIdentity']
    assert state['clockLocation']=='header_outside_support_scroll';require_text_layout(state['clock'])
    fixed=state['fixedAction'];require_text_layout(fixed)
    stop=name not in ('manual','no_service_ready')
    assert fixed['semanticId']==f"product/extraction/{'stop' if stop else 'start'}"
    assert (fixed['stopVisibility']==0)==stop and (fixed['startVisibility']==0)==(not stop)
    if name=='RUNNING':
        assert state['shotState']=='RUNNING' and fixed['enabled'] and fixed['stopEnabled']
        assert reach['initialScrollPx']==reach['restoredScrollPx']==[0,0]
    else:
        assert state['preparationToolsVisibility']==(0 if name in ('UNKNOWN_live','manual','no_service_ready') else 8)
        assert state['preparationToolsSemanticVisible']==(name in ('UNKNOWN_live','manual','no_service_ready'))
        assert state['journalResultFailed']==(name=='journal_unavailable')
    baseline=json.loads((folder/'geometry.json').read_text())
    actual=[x for x in baseline['nodes'] if x.get('semanticId')==fixed['semanticId']]
    assert len(actual)==1 and actual[0]['rectPx']==fixed['rectPx'] and actual[0]['complete']
    def dialog_proof(relative):
        path=folder/relative
        assert relative.startswith('states/extraction-') and '..' not in Path(relative).parts
        proof=require_proof(path);assert proof['captureWindowKind']=='EXPLICIT_WINDOW'
        assert proof['mappingMode']=='MEASURED_WINDOW_BUFFER_TRANSLATION'
        observed=json.loads((path.parent/'geometry.json').read_text())
        attempt=proof['attempts'][proof['acceptedAttempt']-1]
        assert observed==attempt['geometryBefore']['target']==attempt['geometryAfter']['target']
        assert observed['ownerState']==state
        return observed
    density=baseline['densityDpi']/160
    for target in reach['reached']:
        assert abs(target['density']-density)<0.001
        copied=next(x for x in menu if x['semanticKey']==target['semanticKey'])
        assert target['identity']==copied['menuIdentity'] and target['text']==copied['text'] and target['enabled']==copied['enabled']
        assert target['widthPx']>=48*target['density'] and target['heightPx']>=48*target['density']
        observed=dialog_proof(target['proof'])
        matches=[x for x in observed['nodes'] if x.get('semanticId')=='product/extraction/tool/'+target['semanticKey']]
        assert len(matches)==1 and matches[0]==target['layout'];require_text_layout(target['layout'])
    summaries=reach['sourceSummaries']
    assert [x['semanticKey'] for x in summaries] in (['device-summary'],['device-summary','preparation-summary'])
    overview=reach['overview'];assert overview['sourceSummariesPresent'] and overview['scrollRestored']
    assert all(x['text'] and x['text'] in overview['text'] and x['sourceIdentity']>0 for x in summaries)
    require_overview_proof(folder,overview,state)
    assert reach['restoredProof']=='states/extraction-tools-restored/window-frame-sync.json'
    restored=require_proof(folder/reach['restoredProof']);assert restored['captureWindowKind']=='ACTIVITY'
    assert restored==reach['restoredFrameSync']
    restored_geometry=json.loads((folder/'states/extraction-tools-restored/geometry.json').read_text())
    restored_fixed=[x for x in restored_geometry['nodes'] if x.get('semanticId')==fixed['semanticId']]
    assert len(restored_fixed)==1 and restored_fixed[0]['rectPx']==fixed['rectPx'] and restored_fixed[0]['complete']
    return reach

def require_special_support(folder,name):
    basic=['reference-choice','overview']
    expected={'UNKNOWN_live':['choose-beans',*basic,'prepare','cancel-prepare'],
        'manual':basic+['prepare','cancel-prepare'],
        'no_service_ready':['connect-devices','choose-beans',*basic,'prepare','cancel-prepare']}.get(name,basic)
    return require_tools_report(folder,'extraction-support-reachability.json',name,expected)

def require_text_layout(layout,skip_taste=False):
    assert layout['complete']
    for text in layout['textLineBoxes']:
        if skip_taste and text.get('semanticId')=='full-text-details':continue
        assert text['fullViewVisible'] and text['layoutPresent'] and text['lineCount']>0
        assert text['ellipsisCount']==0 and text['layoutHeightPx']<=text['contentHeightPx']
        assert all(x['leftPx']>=0 and x['rightPx']<=text['contentWidthPx'] for x in text['horizontalLayoutLines'])

def require_reach(folder,page,expected_warning=False,expected_review_fields=()):
    if page=='history':
        reach=json.loads((folder/'history-preview-reachability.json').read_text())
        assert reach['completed'] and reach['initialScrollY']==reach['restoredScrollY']==0
        assert reach['exactScrollRestored'] and reach['permanentExplanationIdentityPreserved'] and reach['readOnlyJournalUnchanged']
        controls=['ai-review','compare','full-page','review']
        subjects=['chart','explanation',*(f'note-{field}' for field in expected_review_fields)]
        assert [x['target'] for x in reach['targets']]==controls+subjects
        assert reach['reviewSummaryCount']==len(expected_review_fields)
        assert reach['reviewActionText']==('编辑个人复盘' if expected_review_fields else '写个人复盘')
        assert all(x['visibility']['complete'] for x in reach['targets'])
        phases=[f'history-preview-{x}-reachable' for x in subjects]+['history-preview-restored']
    elif page=='history-detail':
        require_standalone_header(folder)
        reach=json.loads((folder/'detail-business.json').read_text())
        assert reach['completed'] and reach['savedNotesReachable'] and reach['exactScrollRestored']
        assert reach['initialScrollPx']==reach['restoredScrollPx'] and reach['shotIdUnchanged'] and reach['journalUnchanged'] and reach['noEditOrSaveInvoked']
        assert reach['notesSource']=='actual_BrewJournal_Notes_in_actual_details_dialog'
        assert {x['tag'] for x in reach['actionsReachable']} == {'product/history/review','product/history/details','product/history/compare','product/history/ai-review'}
        for action in reach['actionsReachable']:
            require_text_layout(action['layout'])
            proof=require_proof(folder/action['proof'])
            accepted=proof['attempts'][proof['acceptedAttempt']-1]['geometryBefore']['target']
            assert proof['captureWindowKind']=='ACTIVITY' and accepted['action']==action['layout']
            assert accepted['actionWidthDp']>=48 and accepted['actionHeightDp']>=48
        for target in reach['targets']:
            proof=require_proof(folder/target['proof'])
            accepted=proof['attempts'][proof['acceptedAttempt']-1]['geometryBefore']['target']
            assert proof['captureWindowKind']=='EXPLICIT_WINDOW' and accepted['note']==target['layout']
        assert len(reach['targets'])==6 and len({x['target'] for x in reach['targets']})==6
        for target in reach['targets']:require_text_layout(target['layout'])
        assert all(x['visibility']['complete'] for x in reach['targets'])
        phases=[f'detail-note-{index}-reachable' for index in range(6)]+['detail-notes-restored']
    else:
        reach=json.loads((folder/'comparison-reachability.json').read_text())
        assert reach['completed'] and reach['exactScrollRestored'] and reach['cupIdsUnchanged'] and reach['journalUnchanged']
        assert reach['initialScrollPx']==reach['restoredScrollPx'] and len(reach['initialScrollPx'])==2
        assert reach['summaryRowCount']==4 and reach['tasteTargetCount']==2 and reach['toolbarControlCount']==3
        sections=[f'comparison-chart-section-{metric}' for metric in comparison_metrics]
        expected={'comparison-first','comparison-second','comparison-swap',
            *sections,
            'comparison-source-legend','comparison-source-1','comparison-source-2',
            'summary-header','summary-duration','summary-end-scale','summary-taste','taste-A','taste-B',
            'detail-A','notes-A','detail-B','notes-B'}
        # The unknown state requirement comes from the declared source fixture, never inferred from collected target count.
        assert reach['expectedUnknownWarning']==expected_warning==('UNKNOWN' in reach['selectedSourceStatuses'])
        if expected_warning:expected.add('comparison-unknown-warning')
        assert reach['originalFourActionIdentitiesAndOwnershipVerified']
        actual=[target['semanticKey'] for target in reach['targets']]
        assert set(actual)==expected and len(actual)==len(expected)==reach['expectedTargetCount']
        assert [key for key in actual if key in sections]==sections
        assert set(reach['requiredSemanticKeys'])==expected and len(reach['requiredSemanticKeys'])==len(expected)
        assert all(x['visibility']['complete'] for x in reach['targets'])
        for target in reach['targets']:
            if not target['tasteEllipsisRetainsFullDialogSemantics']:require_text_layout(target['layout'],skip_taste=True)
        if expected_warning:
            warning=[(index,target) for index,target in enumerate(reach['targets'])
                     if target['semanticKey']=='comparison-unknown-warning']
            assert len(warning)==1 and len(expected)==22
            index,target=warning[0]
            require_text_layout(target['layout'])
            require_proof(folder/'states'/f'comparison-target-{index}-reachable'/'window-frame-sync.json')
        assert reach['tasteBusinessDialogNotInvoked']
        phases=[f'comparison-target-{index}-reachable' for index in range(len(expected))]+['comparison-scrolls-restored']
    for phase in phases:require_proof(folder/'states'/phase/'window-frame-sync.json')

def expected_history_legend(current,reference):
    has_weight=any(point['weightHundredthsGram'] is not None for point in current+reference)
    return ['chart-metric:PRESSURE','chart-metric:WATER']+(['chart-metric:WEIGHT'] if has_weight else [])+['chart-metric:TEMPERATURE']

def require_embedded_metrics_budget(budget,nodes):
    arrangement=budget['metricsArrangement']
    assert arrangement['schema']=='EMBEDDED_HISTORY_MEASURED_METRICS_V1'
    width=arrangement['availableWidthPx'];default=arrangement['defaultGapPx'];compact=arrangement['compactGapPx']
    assert type(width) is int and width>0 and default>compact>0
    assert len(arrangement['cellIdentities'])==len(set(arrangement['cellIdentities']))==3
    assert all(type(identity) is int and identity>0 for identity in arrangement['cellIdentities'])
    original=arrangement['original'];selected=arrangement['selected'];candidates=arrangement['candidates']
    insufficient=budget['verticalMinimumContentPx']>budget['contentViewportPx']
    assert arrangement['budgetInsufficient']==insufficient
    native_modes={}
    def full(candidate):
        mask=candidate['inlineMask'];resolved=candidate['resolvedInlineMask'];gap=candidate['gapPx']
        assert type(mask) is int and 0<=mask<8 and type(resolved) is int and 0<=resolved<8
        assert gap in (default,compact)
        for field in ('naturalWidthsPx','naturalHeightsPx','measuredWidthsPx','measuredHeightsPx'):
            assert len(candidate[field])==3 and all(type(n) is int and n>=0 for n in candidate[field])
        for index,(w,h) in enumerate(zip(candidate['naturalWidthsPx'],candidate['naturalHeightsPx'])):
            key=(index,bool(mask & (1<<index)))
            assert native_modes.setdefault(key,(w,h))==(w,h), 'Candidate changed native text dimensions'
        total=sum(candidate['naturalWidthsPx'])+gap*2
        assert candidate['totalNaturalWidthPx']==total
        complete=(total<=width and candidate['measuredWidthsPx']==candidate['naturalWidthsPx'] and
            candidate['measuredHeightsPx']==candidate['naturalHeightsPx'] and mask==resolved and
            candidate['measuredHeightPx']==max(candidate['naturalHeightsPx']))
        assert candidate['completeSingleRow']==complete
        return complete
    assert original['inlineMask']==original['resolvedInlineMask']==0 and original['gapPx']==default
    for candidate in [original,*candidates,selected]:full(candidate)
    def best(gap):
        qualified=[c for c in candidates if c['gapPx']==gap and c['completeSingleRow'] and c['measuredHeightPx']<original['measuredHeightPx']]
        return min(qualified,key=lambda c:(c['measuredHeightPx'],bin(c['inlineMask']).count('1'),c['inlineMask'])) if qualified else None
    if not insufficient:
        assert candidates==[];expected=original;reason='budget_sufficient'
    else:
        assert len(candidates) in (8,16)
        assert [(c['gapPx'],c['inlineMask']) for c in candidates]==[(gap,mask) for gap in ([default] if len(candidates)==8 else [default,compact]) for mask in range(8)]
        expected=best(default)
        if expected is not None:
            assert len(candidates)==8;reason='original_spacing_shorter'
        else:
            assert len(candidates)==16;expected=best(compact)
            reason='compact_spacing_shorter' if expected is not None else 'no_complete_shorter_candidate'
            if expected is None:expected=original
    assert selected==expected and arrangement['selectionReason']==reason
    assert budget['metricsResolvedHeightPx']==selected['measuredHeightPx']
    assert budget['metricsInline']==(selected['resolvedInlineMask']==7)
    # Bind the chosen measurement to the actual same-frame view tree, including RTL gaps.
    tags=['product/history/metrics','product/history/elapsed/cell','product/history/weight/cell','product/history/sampled-water/cell']
    actual=[]
    for tag in tags:
        matches=[node for node in nodes if node.get('semanticId')==tag]
        assert len(matches)==1, ('Missing/duplicate measured metric view',tag)
        actual.append(matches[0])
    flow=actual[0]['rectPx']
    assert flow[2]-flow[0]==width and flow[3]-flow[1]==selected['measuredHeightPx']
    cells=[node['rectPx'] for node in actual[1:]]
    for index,box in enumerate(cells):
        assert box[2]-box[0]==selected['measuredWidthsPx'][index]
        assert box[3]-box[1]==selected['measuredHeightsPx'][index]
        assert flow[0]<=box[0]<=box[2]<=flow[2] and flow[1]<=box[1]<=box[3]<=flow[3]
    assert arrangement['layoutDirection'] in (0,1)
    if selected['completeSingleRow']:
        for node in actual:require_text_layout(node)
        assert all(box[1]==flow[1] for box in cells)
        for previous,current in zip(cells,cells[1:]):
            assert (current[0]-previous[2] if arrangement['layoutDirection']==0 else previous[0]-current[2])==selected['gapPx']
    if insufficient:
        assert budget['metricsInlineNaturalWidthPx']==sum(native_modes[(index,True)][0] for index in range(3))+default*2
    return arrangement

def require_embedded_header(evidence,expected_warning):
    budget=evidence['budget']
    for key in ('firstScreenMinimumBeforePx','firstScreenMinimumResolvedPx','firstScreenBudgetSatisfiable',
        'titleNaturalWidthPx','warningNaturalWidthPx','moreOccupationPx','titleWarningRowAvailableWidthPx',
        'titleWarningGapPx','titleWarningWidthFits','titleWarningInlineCondition','titleWarningInlineResolved'):
        assert key in budget,key
    assert budget['titleNaturalWidthPx']>0 and budget['moreOccupationPx']>0 and budget['titleWarningGapPx']>0
    warning=evidence['warning']
    assert (warning is not None)==expected_warning
    fits=expected_warning and budget['titleNaturalWidthPx']+budget['titleWarningGapPx']+budget['warningNaturalWidthPx']<=budget['titleWarningRowAvailableWidthPx']
    inline=fits and budget['firstScreenMinimumBeforePx']>budget['contentViewportPx']
    assert budget['titleWarningWidthFits']==fits and budget['titleWarningInlineCondition']==inline
    assert budget['titleWarningInlineResolved']==inline
    assert budget['firstScreenBudgetSatisfiable']==(budget['firstScreenMinimumResolvedPx']<=budget['contentViewportPx'])
    assert budget['firstScreenMinimumResolvedPx']<=budget['firstScreenMinimumBeforePx']
    if inline:assert budget['firstScreenMinimumResolvedPx']<budget['firstScreenMinimumBeforePx']
    else:assert budget['firstScreenMinimumResolvedPx']==budget['firstScreenMinimumBeforePx']
    if expected_warning:
        assert budget['warningNaturalWidthPx']>0 and warning['semanticId']=='product/history/warning'
        assert evidence['warningText']==warning['textLineBoxes'][0]['text'] and evidence['warningText']
        assert evidence['warningScreenVisibility']['complete']
        require_text_layout(warning)
    else:
        assert budget['warningNaturalWidthPx']==0 and evidence['warningText'] is None and evidence['warningScreenVisibility'] is None

def require_history_special(folder,window,empty_expected,current,reference,expected_warning):
    evidence=window['embeddedHistoryPreview']
    assert json.loads((folder/'history-initial-chart.json').read_text())==evidence
    assert evidence['samePermanentProducerView'] and evidence['externalSiblingAfterChart'] and evidence['sameProjectionSamplingDescription']
    budget=evidence['budget'];assert budget['minimumPlotDp']==96
    require_embedded_header(evidence,expected_warning)
    require_embedded_metrics_budget(budget,window['nodes'])
    assert budget['explanationPlacement']=='same_permanent_producer_view_after_complete_chart_before_notes'
    if evidence['actualPlotHeightDp'] is None:
        assert empty_expected and evidence['actualSampleCount']==0
        assert not any(x.get('operation')=='path' for x in evidence['actualCanvas'])
    else:
        assert evidence['actualPlotHeightDp']>=96 and evidence['initialVisiblePlotHeightDp']>=96
        if window['fontScale']==1.0:
            assert evidence['chart']['complete'] and evidence['axisInk']
            assert all(x['completeInVisiblePlotView'] for x in evidence['axisInk'])
    assert [action['observation']['semanticId'] for action in evidence['legendActions']]==expected_history_legend(current,reference)
    assert all(x['screenVisibility']['complete'] and x['heightPx']>=108 for x in evidence['legendActions'])

def require_standalone_header(folder):
    report=json.loads((folder/'standalone-header-reachability.json').read_text())
    assert report['schema']=='STANDALONE_NATIVE_HEADER_REACH_V1' and report['completed']
    assert report['beforeState']==report['afterState']
    initial=report['initial']; restored=report['restored']
    assert initial==restored and len(initial['texts'])>=12
    assert len({t['identity'] for t in initial['texts']})==len(initial['texts'])
    metrics=('PRESSURE','WATER','FLOW','TEMPERATURE') if initial['controls'][2]['semanticId']=='chart-metric:FLOW' else ('PRESSURE','WATER','WEIGHT','TEMPERATURE')
    expected=['chart-metric:'+metric for metric in metrics]
    assert [c['semanticId'] for c in initial['controls']]==expected
    assert len({c['identity'] for c in initial['controls']})==4
    tags={t['semanticId'] for t in initial['texts']}
    for metric in metrics:
        assert {f'product/extraction/metric/{metric}/{part}' for part in ('name','number','unit')} <= tags
        # Ranges may live in the explicit, independently captured metric info dialog.
        if 'chart-range:'+metric not in tags:
            assert (folder/'standalone-metric-ranges.json').is_file(), 'Missing on-demand range evidence'
            ranges=json.loads((folder/'standalone-metric-ranges.json').read_text())
            assert ranges['completed']
            entries=[x for x in ranges['ranges'] if x['metric']==metric]
            assert len(entries)==1
            entry=entries[0];proof=require_proof(folder/entry['proof'])
            target=proof['attempts'][proof['acceptedAttempt']-1]['geometryBefore']['target']
            assert proof['captureWindowKind']=='EXPLICIT_WINDOW' and target==entry['target']
            control=next(x for x in initial['controls'] if x['semanticId']=='chart-metric:'+metric)
            expected_range=control['contentDescription'].split('; ',1)[1].split(';',1)[0]
            assert target['rangeText']==target['expectedRange']==expected_range and target['rangeText'] and target['explanation']
            assert target['range']['complete']
    def accepted(relative,snapshot):
        assert relative.startswith('states/detail-header-') and relative.endswith('/window-frame-sync.json')
        assert '..' not in Path(relative).parts and not Path(relative).is_absolute()
        proof=require_proof(folder/relative)
        assert proof['captureWindowKind']=='ACTIVITY'
        attempt=proof['attempts'][proof['acceptedAttempt']-1]
        target=attempt['geometryBefore']['target']
        assert target==attempt['geometryAfter']['target']
        assert target['standaloneHeader']==snapshot
        plot=target['standaloneHistoryPlot']
        if plot['plotPresent']:assert plot['actualPlotHeightDp']>=160  # Legend reveal may scroll the plot out of view.
        else:assert plot['emptySamples'] and plot['actualSampleCount']==0
        assert json.loads((folder/relative).with_name('geometry.json').read_text())==target
        density=target['densityDpi']/160
        assert target['densityDpi']==360
        for text in snapshot['texts']:
            matches=[n for n in target['nodes'] if n.get('semanticId')==text['semanticId'] and
                     n['rectPx']==text['visibility']['rectPx'] and len(n['textLineBoxes'])==1 and n['textLineBoxes'][0]['text']==text['text']]
            assert len(matches)==1
            actual=matches[0]['textLineBoxes'][0]
            assert actual['lineCount']==text['lineCount'] and actual['ellipsisCount']==0
        for control in snapshot['controls']:
            matches=[n for n in target['nodes'] if n.get('semanticId')==control['semanticId']]
            assert len(matches)==1 and matches[0]['rectPx']==control['layout']['rectPx']==control['visibility']['rectPx']
            actual=matches[0];left,top,right,bottom=actual['rectPx']
            assert abs(control['widthDp']-(right-left)/density)<0.001
            assert abs(control['heightDp']-(bottom-top)/density)<0.001
            assert right-left>=48*density and bottom-top>=48*density
        return target
    accepted('states/detail-header-initial/window-frame-sync.json',initial)
    assert report['restoredProof']=='states/detail-header-restored/window-frame-sync.json'
    accepted(report['restoredProof'],restored)
    coverage=[set() for _ in initial['texts']];controls=set()
    assert report['pages']
    for page in report['pages']:
        current=page['snapshot'];accepted(page['proof'],current)
        assert current['headerIdentity']==initial['headerIdentity']
        assert len(current['texts'])==len(initial['texts']) and len(current['controls'])==4
        viewport=current['viewport']
        assert current['headerVisibility']['screenMappingVerified']
        assert viewport==current['headerVisibility']['visibleRectPx']
        assert viewport[2]>viewport[0] and viewport[3]>viewport[1]
        for index,(before,text) in enumerate(zip(initial['texts'],current['texts'])):
            assert all(text[k]==before[k] for k in ('identity','semanticId','text','lineCount'))
            assert text['text'] and text['lineCount']>0 and len(text['rows'])==text['lineCount']
            assert text['lineCoordinateSource']=='TextView.getLineBounds + native_Layout_horizontal_advance + actual_ancestor_clip'
            clip=text['visibility']['visibleRectPx']
            assert [r['line'] for r in text['rows']]==list(range(text['lineCount']))
            assert [(r['start'],r['end']) for r in text['rows']]==[(r['start'],r['end']) for r in before['rows']]
            assert text['rows'][0]['start']==0 and text['rows'][-1]['end']==len(text['text'].encode('utf-16-le'))//2
            for row in text['rows']:
                assert row['ellipsisCount']==0
                left,top,right,bottom=row['rectPx']
                complete=text['visibility']['screenMappingVerified'] and max(viewport[0],clip[0])<=left<=right<=min(viewport[2],clip[2]) and max(viewport[1],clip[1])<=top<bottom<=min(viewport[3],clip[3])
                assert row['complete']==complete
                if complete:coverage[index].add(row['line'])
        for index,control in enumerate(current['controls']):
            assert all(control[k]==initial['controls'][index][k] for k in ('identity','semanticId','widthDp','heightDp'))
            assert control['widthDp']>=48 and control['heightDp']>=48
            assert control['layout']['complete']==control['visibility']['complete']
            if control['layout']['complete']:
                assert control['visibility']['screenMappingVerified']
                left,top,right,bottom=control['layout']['rectPx']
                assert viewport[0]<=left<right<=viewport[2] and viewport[1]<=top<bottom<=viewport[3]
                controls.add(index)
    assert all(lines==set(range(text['lineCount'])) for lines,text in zip(coverage,initial['texts']))
    assert controls==set(range(4))

def require_standalone(folder,window,empty_expected):
    evidence=window['standaloneHistoryPlot']
    assert json.loads((folder/'standalone-history-plot.json').read_text())==evidence
    assert evidence['budgetSource']=='deep_copy_existing_StandaloneHistoryPlot.productLayoutEvidence'
    budget=evidence['budget']
    assert budget['minimumPlotDp']==160 and budget['actualRendererMode']=='LIVE'
    assert budget['chartFirst']
    assert budget['chartBudgetSource']=='complete_native_readouts_below_same_renderer_160dp_plot'
    for key in ('availableHeightPx','availableWidthPx','resolvedChromeNaturalPx',
                'chartNativeHeaderNaturalPx','chartActualPaintAxisMinimumPx','chartMinimumPx','contentHeightPx','localContentScroll'):
        assert key in budget,(folder,key)
    assert evidence['emptySamples']==empty_expected
    if evidence['plotPresent']:
        assert evidence['actualPlotHeightDp']>=160 and evidence['visiblePlotHeightDp']>=160
        assert evidence['plotView']['screenMappingVerified']
        assert evidence['plotBoundsScreenPx'] and evidence['visiblePlotBoundsScreenPx']
    else:
        assert empty_expected and evidence['actualSampleCount']==0
        assert not any(x.get('operation')=='path' for x in evidence['actualCanvas'])

for path in manifests:
    m=json.loads(path.read_text()); folder=path.parent
    assert m['sourceSha']==root.name and m['realProductActivity'] and not m['specimenOnly']
    assert m['visualAcceptance']=='ASTRA_PENDING' and m['layoutStatus']!='FAIL'
    assert m['overallStatus']=='PASS_MECHANICAL_ONLY_NOT_VISUAL_ACCEPTANCE' and m['isolationStatus']=='PASS_ISOLATION_ONLY'
    key=(m['page'],m['profile']); assert key not in seen; seen.add(key)
    assert m['fontSha256']=='a3041811a78c361b1de50f953c805e0244951c21c5bd412f7232ef0d899af0da'
    assert tuple(m['wholeWindowPngSizePx'])==struct.unpack('>II',(folder/'window.png').read_bytes()[16:24])==(2560,1600)
    assert m['window']['densityDpi']==360 and m['window']['locale'].startswith('zh')
    assert m['window']['uiModeNightMeaning']==m['profile'].split('-font-')[0].rsplit('-',1)[-1]
    assert struct.pack('>f',m['window']['fontScale'])==struct.pack('>f',float(m['profile'].rsplit('-font-',1)[-1]))  # exact Float32, no tolerance
    assert m['window']['imeVisible'] is False
    assert m['initialFrameSync']['protocolVersion']==2 and m['initialFrameSync']['accepted']
    require_proof(folder/'window-frame-sync.json')
    for name,value in m['fileSha256'].items(): assert sha(folder/name)==value, (path,name)
    isolation=json.loads((folder/'fixture-isolation.json').read_text())
    assert isolation['sampleFailures']==[] and isolation['sampleFailureScopeCase']==folder.name and isolation['sampleFailureOwnedScope']
    assert isolation['status']=='PASS_ISOLATION_ONLY' and isolation['businessDiskByteUnchanged'] and isolation['typedPreferencesRestored']
    assert 'androidxProfileInstallerMarkerBeforeSha256' in isolation and 'androidxProfileInstallerMarkerAfterSha256' in isolation
    for marker in ('androidxProfileInstallerMarkerBeforeSha256','androidxProfileInstallerMarkerAfterSha256'):
        assert isolation[marker] is None or (isinstance(isolation[marker],str) and len(isolation[marker])==64)
    proof_files=list(folder.rglob('*-frame-sync.json'))
    assert proof_files, path
    for proof_file in proof_files:
        proof=require_proof(proof_file)
        if proof['captureWindowKind']=='ACTIVITY': require_same_frame_capture(proof_file.parent,proof)
    assert isolation['originalLazyIdentityAndInitializedRestored'] and isolation['legacyUnchanged']
    assert isolation['allActivitiesDestroyed'] and isolation['historyDetailReadersTerminated'] and isolation['comparisonReaderPoolsTerminated']
    assert isolation['mainQueueBarrierAfterReaders'] and isolation['scopedWritersTerminated']
    assert (folder/'geometry.json').is_file() and (folder/'fixture.json').is_file()
    fixture=json.loads((folder/'fixture.json').read_text())
    if m['page']=='history':
        preview=m['window']['embeddedHistoryPreview']
        assert preview['budgetSource']=='deep_copy_existing_EmbeddedHistoryPreview.productLayoutEvidence'
        assert preview['samePermanentProducerView'] and preview['externalSiblingAfterChart'] and preview['sameProjectionSamplingDescription']
        budget=preview['budget']
        require_embedded_header(preview,False)
        require_embedded_metrics_budget(budget,m['window']['nodes'])
        for name in ('availableHeightPx','contentViewportPx','headerAndMetricsNaturalPx',
            'chartNativeHeaderNaturalPx','chartActualPaintAxisMinimumPx','chartMinimumPx','chartMarginsPx','fullNaturalPx',
            'chartLegendNaturalPx','externalExplanationNaturalPx','externalExplanationTopMarginPx','chartOverlayPaddingPx'):
            assert name in budget,(path,name)
        assert budget['contentViewportPx']==budget['availableHeightPx']
        assert budget['minimumPlotDp']==96 and budget['chartLegendNaturalPx']>0 and budget['externalExplanationNaturalPx']>0
        assert budget['explanationPlacement']=='same_permanent_producer_view_after_complete_chart_before_notes'
        assert preview['actualPlotHeightDp']>=96 and preview['initialVisiblePlotHeightDp']>=96
        assert fixture['historyReferenceSamples']==[] and any(point['weightHundredthsGram'] is not None for point in fixture['firstSamples'])
        assert [action['observation']['semanticId'] for action in preview['legendActions']]==expected_history_legend(fixture['firstSamples'],fixture['historyReferenceSamples'])
        assert all(action['screenVisibility']['complete'] and action['heightPx']>=108 for action in preview['legendActions'])
        assert json.loads((folder/'history-initial-chart.json').read_text())==preview
        assert json.loads((folder/'geometry.json').read_text())['embeddedHistoryPreview']==preview
        if m['window']['fontScale']==1.0:
            assert preview['chart']['complete'] and preview['axisInk']
            assert all(ink['completeInVisiblePlotView'] for ink in preview['axisInk'])
    if m['page']!='extraction':
        require_reach(folder,m['page'],expected_review_fields=('taste','next') if m['page']=='history' else ())
        if m['page']=='history-detail':require_standalone(folder,m['window'],False)
        assert isolation['noServiceBeforeOriginalDelegateRestore']
        if m['page']=='history':
            assert isolation['historyRootSingleReadOnlyServiceObserved'] and isolation['historyRootServiceDestroyed']
        else:
            assert not isolation['historyRootSingleReadOnlyServiceObserved'] and not isolation['historyRootServiceDestroyed']
        business_name={'history':'history-business.json','history-detail':'detail-business.json','comparison':'comparison-business.json'}[m['page']]
        business=json.loads((folder/business_name).read_text()); assert business['completed']
        if m['page']=='comparison':
            assert business['swapRecreateIdsAndCharts'] and business['recreatedScrollY']>0
            assert business['placeholderClearsIdentityAndProjection'] and business['journalUnchanged']
            assert [case['metric'] for case in business['cases']]==comparison_metrics
            for case in business['cases']:
                assert case['canvasCupPaths']==(['B'] if case['metric']=='YIELD' else ['A','B'])
                require_proof(folder/'states'/f"metric-{case['metric'].lower()}"/'window-frame-sync.json')
        special=json.loads((folder/'special-states/manifest.json').read_text())
        assert special['sourceSha']==m['sourceSha'] and special['profile']==m['profile'] and special['page']==m['page']
        assert special['completed'] and special['realProductActivity'] and special['synthetic']
        assert special['mainConfigurationCountContribution']==0 and special['actualAdditionalActivityCaptures']==5
        assert special['visualAcceptance']=='ASTRA_PENDING' and set(special['expectedCases'])==set(expected_specials)
        assert len(special['cases'])==5 and {case['case'] for case in special['cases']}==set(expected_specials)
        assert m['historySpecialStates']==special
        for case in special['cases']:
            assert case['status']=='PASS_MECHANICAL_ONLY_NOT_VISUAL_ACCEPTANCE' and case['visualAcceptance']=='ASTRA_PENDING'
            assert case['shotId']==expected_specials[case['case']] and case['page']==m['page']
            assert case['readOnlyModelsUnchanged']
            if m['page']=='history':
                assert case['singleReadOnlyHistoryRootService'] and not case['noServiceOrClockOverride']
            else:
                assert not case['singleReadOnlyHistoryRootService'] and case['noServiceOrClockOverride']
            assert case['actualRawSamples']==case['declaredSamples']
            target=folder/'special-states'/case['case']
            assert json.loads((target/'case.json').read_text())==case
            assert struct.unpack('>II',(target/'window.png').read_bytes()[16:24])==(2560,1600)
            observed=json.loads((target/'geometry.json').read_text())
            assert observed['densityDpi']==m['window']['densityDpi'] and observed['fontScale']==m['window']['fontScale']
            assert observed['uiModeNightMeaning']==m['window']['uiModeNightMeaning'] and not observed['imeVisible']
            require_proof(target/'window-frame-sync.json')
            require_reach(target,m['page'],expected_warning=case['observation']['status']=='UNKNOWN',
                expected_review_fields=('next',) if m['page']=='history' and case['case']=='sample-gap' else ())
            if m['page']=='history-detail':require_standalone(target,observed,case['case']=='missing-samples')
            if m['page']=='history':
                assert case['declaredReferenceSamples']==[]
                if case['case']=='missing-samples':assert case['declaredSamples']==[]
                require_history_special(target,observed,case['case']=='missing-samples',case['declaredSamples'],case['declaredReferenceSamples'],case['case']=='unknown-observation')
            assert case['frameSync']['protocolVersion']==2 and case['frameSync']['accepted']
            segments=case['actualProjectedSegments']; vertices=case['actualCanvasCurrentMetricVertexCounts']
            assert vertices==[len(segment) for segment in segments] and len(segments)==case['actualCanvasCurrentMetricPathCount']
            if case['case']=='missing-samples':
                assert not case['actualRawSamples'] and not segments and not vertices
                if m['page']=='comparison': assert case['bothCupsMissingYieldNoPlot']
                else: assert case['displayedElapsed']=='30.0' and case['displayedWeight']=='36.00' and case['displayedLastSampleWater']=='—'
            elif case['case']=='unknown-observation':
                fact=case['observation']; assert fact['status']=='UNKNOWN' and fact['endedAtMs'] is None and fact['elapsedMs'] is None and fact['weightHundredthsGram'] is None
                assert case['unknownIsNotEnded'] and case['unknownWarning']['complete']
                if m['page']!='comparison': assert case['displayedElapsed']=='—' and case['displayedWeight']=='—'
            elif case['case']=='no-notes':
                if m['page']=='comparison': assert case['blankNotesPlaceholder']=='—' and case['blankTasteDisclosureDisabled']
                elif m['page']=='history-detail': assert case['blankNotesPlaceholderCount']>0
            elif case['case']=='sample-gap':
                assert len(segments)==2 and segments[0][-1]==3000 and segments[1][0]==8000
                assert not case['actualWaterResetTimesMs']
            elif case['case']=='water-reset':
                assert case['metric']=='WATER' and case['actualWaterResetTimesMs']==[15000]
                assert len(segments)==2 and segments[0][-1]==14000 and segments[1][0]==15000
            special_captures+=1
    else:
        # Full M5 may not report success without the reviewed real RUNNING service proof.
        main_header=require_chart_header(folder,['pressure','water','weight','temperature'])
        assert m['chartHeaderReachability']==main_header
        assert main_header['initialState']['shotState']=='RUNNING'
        assert main_header['initialState']['traceIdentity']=='m5-live-shot'
        live=json.loads((folder/'extraction-business.json').read_text())
        assert live['actualMockStart'] and live['running'] and live['lastSampleElapsedMs']==24600
        assert live['sameMonotonicDomain'] and live['realSystemClockEvidenceDeadline'] and live['originalRecoveryAndCredentialsUntouched']
        assert live['activeTraceIdentity']=='m5-live-shot' and live['scaleMeaning']=='scale_reading_not_tared_cup_mass'
        assert isolation['scopedServiceDestroyed'] and isolation['serviceOwnerCallbacksRemoved'] and isolation['serviceHandlersDrained']
        assert isolation['serviceHubClosed'] and isolation['extractionActivityUnboundAndRefreshRemoved']
        assert isolation['originalVisibilityObserversPreserved'] and isolation['serviceOriginalLazyIdentityAndInitializedRestored']
        assert isolation['mockClockRemovedAfterAllOwnersDrained']
        reach=require_tools_report(folder,'extraction-reachability.json','RUNNING',['reference-choice','overview'])
        assert reach['initialState']['traceIdentity']=='m5-live-shot'
        special=json.loads((folder/'special-states/manifest.json').read_text())
        assert m['extractionSpecialStates']==special and special['completed']
        assert special['sourceSha']==m['sourceSha'] and special['profile']==m['profile'] and special['page']=='extraction'
        assert special['synthetic'] and special['hardwareMeasurement'] is False and special['realProductActivity'] and special['visualAcceptance']=='ASTRA_PENDING'
        assert special['expectedCases']==extraction_special_names and special['mainConfigurationCountContribution']==0
        assert special['scenarioShotIds']==extraction_scenario_ids
        contract=json.loads((folder/'special-states/id-contract.json').read_text())
        assert contract['realShotSamplesStoreSaveAndLoad'] and set(contract['cases'])==set(extraction_special_names)
        for name,id in extraction_scenario_ids.items():
            evidence=contract['cases'][name]
            sample=folder/'special-states/id-contract'/f'samples-{id}.tsv'
            assert evidence['shotId']==id and sample.is_file() and sha(sample)==evidence['sha256']
            assert sample.read_text().splitlines()==['# openhoyi-shot-points-v3','0\t90\t100\t6\t9300\t\t\ttrue']
        assert special['actualAdditionalActivityCaptures']==len(special['cases'])==12
        assert [case['case'] for case in special['cases']]==extraction_special_names
        assert m['completedSpecialCases']==extraction_special_names and m['pendingSpecialCases']==[]
        states={'STARTING':'STARTING','STOP_REQUESTED':'STOP_REQUESTED','UNKNOWN_live':'OUTCOME_UNKNOWN',
            'no_service_ready':'IDLE','manual':'IDLE'}
        three_metric_cases={'STARTING','no_scale','stale_scale','no_service_ready','missing_samples'}
        for case in iter_extraction_cases(folder/'special-states',special,m['sourceSha'],m['profile'],
                extraction_special_names,extraction_scenario_ids,root):
            name=case['case'];target=folder/'special-states'/name
            metrics=['pressure','water','weight','temperature']
            header=require_chart_header(target,metrics,action='start' if name in ('manual','no_service_ready') else 'stop')
            assert case['chartHeaderReachability']==header
            assert case['supportReachability']==require_special_support(target,name)
            assert header['initialState']['shotState']==case['actualState']
            assert header['initialState']['manualShotActive']==case['actualManualShotActive']
            assert header['initialState']['traceIdentity']==case['actualTraceIdentity']
            assert header['initialState']['curveId']==case['actualCurveId']
            assert len(header['initialState']['ownerPoints'])==case['actualSampleCount']
            assert header['initialState']['journalResultFailed']==(name=='journal_unavailable')
            assert case['status']=='PASS_MECHANICAL_ONLY_NOT_VISUAL_ACCEPTANCE'
            assert case['synthetic'] and case['hardwareMeasurement'] is False and case['realProductActivity'] and case['visualAcceptance']=='ASTRA_PENDING'
            assert case['actualState']==states.get(name,'RUNNING')
            assert case['actualManualShotActive']==(name=='manual')
            assert case['actualRunningService']==(name!='no_service_ready')
            assert case['actualOfferedFrameSerial']==len(case['offeredMachineFrames'])
            assert case['actualSampleCount']==case['actualOfferedFrameSerial']
            assert case['declaredShotId']==extraction_scenario_ids[name]
            assert case['actualTraceIdentity']==(None if name=='no_service_ready' else extraction_scenario_ids[name])
            assert case['actualCurveId']==('manual' if name=='manual' else None if name=='no_service_ready' else 'factory-v3-002')
            assert case['shotId']==(None if name in ('manual','no_service_ready') else extraction_scenario_ids[name])
            assert case['frameSync']['protocolVersion']==2 and case['frameSync']['accepted']
            assert json.loads((target/'case.json').read_text())==case
            fixture=json.loads((target/'fixture.json').read_text())
            assert fixture['case']==name and fixture['synthetic'] and fixture['hardwareMeasurement'] is False
            assert fixture['declaredShotId']==extraction_scenario_ids[name]
            assert fixture['offeredMachineFrames']==case['offeredMachineFrames']
            assert fixture['operationInputs']==case['operationInputs']
            if name=='no_service_ready':
                assert fixture['serviceSetup']==case['serviceSetup']=={
                    'kind':'fixture_idle_owner_shutdown_after_actual_host_bound',
                    'synthetic':True,'idleBeforeShutdown':True,'sameBoundOwner':True}
            operations=case['operationInputs']
            expected_operations=[] if name in ('manual','no_service_ready') else ['start_requested']
            if name not in ('manual','no_service_ready','STARTING'):expected_operations.append('start_completed')
            if name=='STOP_REQUESTED':expected_operations.append('manual_stop_requested')
            if name=='UNKNOWN_live':expected_operations.append('coffee_ready_changed')
            assert [item['kind'] for item in operations]==expected_operations
            assert [item['ordinal'] for item in operations]==list(range(1,len(operations)+1))
            assert all(item['synthetic'] for item in operations)
            if operations:
                request=operations[0]['requestId']
                assert isinstance(request,int) and request>0
                if len(operations)>1 and operations[1]['kind']=='start_completed':
                    assert operations[1]['requestId']==request and operations[1]['result']=='synthetic_Success'
            if name=='STARTING':assert case['actualState']=='STARTING' and len(operations)==1
            if name=='STOP_REQUESTED':
                assert operations[-1]['completion']=='not_offered' and operations[-1]['requestId']>operations[0]['requestId']
            if name=='UNKNOWN_live':assert operations[-1]['state']=='DISCONNECTED'
            own=json.loads((target/'fixture-isolation.json').read_text())
            assert own['sampleFailures']==[] and own['sampleFailureScopeCase']==name and own['sampleFailureOwnedScope']
            assert own['status']=='PASS_ISOLATION_ONLY' and own['businessDiskByteUnchanged'] and own['allActivitiesDestroyed']
            assert own['scopedServiceDestroyed'] and own['mockClockRemovedAfterAllOwnersDrained']
            assert len(case['offeredMachineFrames'])==len({x['serial'] for x in case['offeredMachineFrames']})
            assert [x['serial'] for x in case['offeredMachineFrames']]==list(range(1,len(case['offeredMachineFrames'])+1))
            assert all(x['actualNewPoints']==x['pointsAfter']-x['pointsBefore'] for x in case['offeredMachineFrames'])
            require_proof(target/'window-frame-sync.json')
            assert tuple(struct.unpack('>II',(target/'window.png').read_bytes()[16:24]))==(2560,1600)
            if name=='missing_samples':assert case['actualSampleCount']==0 and not case['actualWaterSegments']
            if name=='water_reset':assert case['actualWaterResetsMs']==[3000] and len(case['actualWaterSegments'])==2
            if name=='sample_gap':assert len(case['actualWaterSegments'])==2 and not case['actualWaterResetsMs']
            if name=='no_scale':assert case['actualScaleState']=='DISCONNECTED'
            if name=='UNKNOWN_live':assert case['actualCoffeeState']=='DISCONNECTED' and case['actualSampleCount']>0
            if name=='historical_reference_toggle':
                assert case['referenceToggleActualSavedJournal'] and case['selectionAndScrollRestored'] and case['currentCupAndJournalUnchanged']
                assert case['referenceOnCount']>0
                eligible=case['eligibleReferenceIds'];assert eligible and len(eligible)==len(set(eligible))
                assert case['selectedReferenceId'] in eligible
                routes=case['referenceChooserSelections'];assert len(routes)==2
                for route,index in zip(routes,(eligible.index(case['selectedReferenceId'])+1,0)):
                    require_reference_tools_route(target,route,index,len(eligible))
                for phase in ('on','off','restored'):
                    require_proof(target/'states'/f'extraction-reference-{phase}'/'window-frame-sync.json')
                for phase,field in (('on','referenceOnChartHeaderReachability'),('off','referenceOffChartHeaderReachability'),
                    ('restored','referenceRestoredChartHeaderReachability')):
                    reference_folder=target/'states'/f'extraction-reference-{phase}'
                    assert case[field]==require_chart_header(reference_folder,
                        ['pressure','water','weight','temperature'],caption=phase=='on')
                    assert (case[field]['initialState']['referenceId'] is not None)==(phase=='on')
            if name=='journal_unavailable':
                assert case['actualJournalResultFailed'] and case['chooserOnlyOffNoFakeRecord']
                require_reference_tools_route(target,case['journalUnavailableReferenceTools'])
                dialog=target/'states/extraction-journal-unavailable-dialog'
                dialog_frame=require_proof(dialog/'window-frame-sync.json')
                actual=json.loads((dialog/'geometry.json').read_text())
                assert case['journalUnavailableDialog']==actual and case['journalUnavailableDialogFrameSync']==dialog_frame
                assert json.loads((dialog/'typography.json').read_text())==actual['allNativeText']
                assert tuple(struct.unpack('>II',(dialog/'window.png').read_bytes()[16:24]))==(2560,1600)
                assert actual['listCount']==1 and actual['journalResultFailed'] and actual['referenceId'] is None
                assert actual['chartReferenceCount']==0 and actual['shotState']==case['actualState']
                assert actual['traceIdentity']==case['actualTraceIdentity'] and actual['sampleCount']==case['actualSampleCount']
                activity_state=case['journalUnavailableInitialState']
                assert case['journalUnavailableBeforeDialogState']==activity_state
                assert actual['activityState']==activity_state
                assert case['journalUnavailableChoiceState']==activity_state
                assert case['journalUnavailableRestoredState']==activity_state
                assert activity_state['journalResultFailed'] and activity_state['referenceId'] is None
                assert activity_state['chartReference']==[] and len(activity_state['ownerPoints'])==case['actualSampleCount']
                assert isinstance(activity_state['chartPoints'],list)
                assert activity_state['shotState']==case['actualState'] and activity_state['traceIdentity']==case['actualTraceIdentity']
                assert activity_state['chartTraceIdentity']==case['actualTraceIdentity']
                assert isinstance(activity_state['journalExport'],str) and activity_state['journalExport']
                assert len(activity_state['headerScrollPx'])==2
                assert activity_state['fixedAction']['semanticId'] in ('product/extraction/start','product/extraction/stop')
                assert activity_state['fixedAction']['identity']>0 and len(activity_state['fixedAction']['rectPx'])==4
                assert activity_state['fixedAction']['visibility']==0
                assert all(key in activity_state for key in ('manualShotActive','curveId','pendingStartId','pendingStopId','referenceCurveId'))
                assert actual['windowIdentity']>0 and actual['decorIdentity']>0 and actual['tokenIdentity']>0
                assert actual['ownerActivityIdentity']>0 and len(actual['decorOriginScreenPx'])==2
                assert all(x>0 for x in actual['decorSizePx']) and len(actual['safeRectScreenPx'])==4
                assert actual['title']['text'] and actual['off']['text'] and actual['cancel']['text']
                for role in ('title','off','cancel'):
                    require_text_layout(actual[role]['layout'])
                    assert actual[role]['identity']>0 and actual[role]['textSizePx']>0
                    assert isinstance(actual[role]['textColor'],int)
                assert len(actual['allNativeText'])>=3 and actual['density']>0
                assert all(value>=48*actual['density'] for value in actual['offTouchPx']+actual['cancelTouchPx'])
                choice=target/'states/extraction-journal-unavailable-choice'
                restored=target/'states/extraction-journal-unavailable-restored'
                assert case['journalUnavailableChoiceFrameSync']==require_proof(choice/'window-frame-sync.json')
                assert case['journalUnavailableRestoredFrameSync']==require_proof(restored/'window-frame-sync.json')
                assert case['journalUnavailableInitialScrollPx']==case['journalUnavailableRestoredScrollPx']
            extraction_special_captures+=1
            del case
    assert 'noBackupFilesDir' in isolation and isolation['noBackupFilesDir'] in isolation['businessDiskRoots']
    assert (folder/'baseline-alignment.json').is_file()
    history_pending=['STARTING','STOP_REQUESTED','UNKNOWN_live','no_scale','stale_scale',
        'no_service_ready','manual','historical_reference_toggle','journal_unavailable']
    assert m['pendingSpecialCases']==([] if m['page']=='extraction' else history_pending)
    charts=m['window']['charts']
    if m['page']=='comparison':
        assert [chart['metric'] for chart in charts]==comparison_metrics
        # Other sections have actual Canvas evidence when scrolled into view, in the business proof.
        charts=charts[:1]
    for chart in charts: assert chart['canvasEvidence'], path

assert seen=={(page,f'tablet-user-landscape-{theme}-font-{scale}') for page in ('extraction','history','history-detail','comparison') for theme in ('light','dark') for scale in ('1.0','1.3')}
assert special_captures==60, f'Expected 60 separate historical special-state page captures, got {special_captures}'
assert extraction_special_captures==48, f'Expected 48 separate Extraction special-state captures, got {extraction_special_captures}'
(root/'capture-summary.json').write_text(json.dumps({'realConfigurations':16,'sourceSha':root.name,
    'historicalSpecialStateActivityCaptures':special_captures,'specialStatesCountedAsMainConfigurations':False,
    'extractionSpecialStateActivityCaptures':extraction_special_captures,
    'visualAcceptance':'ASTRA_PENDING','specimenImagesUsedAsProductEvidence':False},indent=2)+'\n')
print('EXTRACTION_HISTORY_VISUAL_MIGRATION_RETAINED configurations=16 historicalSpecialStateActivities=60 actualActivities=true visualAcceptance=ASTRA_PENDING')
VERIFY_PY
