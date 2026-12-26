import React, { useCallback, useEffect, useRef, useState } from 'react';
import { AppState, Pressable, ScrollView, StyleSheet, View } from 'react-native';
import { Text } from '../components/AppText';
import { useAppAlert } from '../components/AppDialog';
import { Background, Card, Toggle, TopBar } from '../components/UI';
import { ClearScreenNative, type CleanupAccess, type CleanupTarget } from '../native/ClearScreenNative';
import { C, COMPACT_UI } from '../theme';
import { t } from '../i18nCore';

const CHECK_TIMEOUT_MS = 30_000;
const ACCESS_TIMEOUT_MS = 8_000;

/** A hung native call must surface as a sentence instead of an endless「检查中…」. */
const withTimeout = <T,>(work: Promise<T>, ms: number): Promise<T> =>
  new Promise<T>((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error(`超过 ${Math.round(ms / 1000)} 秒没有响应`)), ms);
    work.then(
      value => { clearTimeout(timer); resolve(value) },
      error => { clearTimeout(timer); reject(error) },
    );
  });

export default function QuickComponentsScreen({ onBack }: { onBack: () => void }) {
  const showAlert = useAppAlert();
  const [access, setAccess] = useState<CleanupAccess>({ running: false, granted: false });
  const [accessKnown, setAccessKnown] = useState(false);
  const [targets, setTargets] = useState<CleanupTarget[]>([]);
  const [targetsScanned, setTargetsScanned] = useState(false);
  const [busy, setBusy] = useState('');
  const pendingInspect = useRef(false);
  const entryInspectStarted = useRef(false);
  const guideSeen = useRef<boolean | null>(null);
  const guideReady = useRef<Promise<boolean> | null>(null);
  useEffect(() => {
    guideReady.current = ClearScreenNative.isQuickComponentsGuideSeen()
      .catch(() => true)
      .then(seen => { if (guideSeen.current === null) guideSeen.current = seen; return seen });
  }, []);
  /** Persist as soon as it is shown, so later checks and later taps stay quiet. */
  const markGuideSeen = () => {
    guideSeen.current = true;
    void ClearScreenNative.setQuickComponentsGuideSeen().catch(() => undefined);
  };
  const showSwitchGuide = () => {
    markGuideSeen();
    showAlert('开关怎么用', '开关打开：净屏正在帮你关掉这个组件的广告。开关关闭：这个组件恢复原样、正常启用。停用不会卸载应用，随时打开开关就能恢复。', [
      { text: '知道了' },
    ], { tone: 'info' });
  };
  const refreshAccess = useCallback(async () => {
    try { setAccess(await withTimeout(ClearScreenNative.getCleanupAccessStatus(), ACCESS_TIMEOUT_MS)) }
    catch { setAccess({ running: false, granted: false }) }
    finally { setAccessKnown(true) }
  }, []);
  useEffect(() => {
    void refreshAccess();
    const listener = AppState.addEventListener('change', state => {
      if (state === 'active') void refreshAccess();
    });
    return () => listener.remove();
  }, [refreshAccess]);

  const fail = (title: string, error: unknown) =>
    showAlert(title, explainError(error), undefined, { tone: 'error' });
  const connected = access.adbConnected || (access.running && access.granted);
  const openAccessibility = () => {
    void ClearScreenNative.openAccessibilitySettings().catch(error => fail('无法打开系统设置', error));
  };
  /** All on this phone: read the pairing code via the accessibility service and pair in the background. */
  const startPhonePairing = async () => {
    try {
      setBusy('pair');
      const adb = await ClearScreenNative.getAdbAccessStatus();
      if (!adb.supported) {
        showAlert('这一档需要你自己关', '这台手机是 Android 10 或更早的系统，没有「无线调试」，净屏没法自己拿到改系统开关的权限。这些开关只能到系统设置里手动关。', [
          { text: '知道了', style: 'cancel' },
          { text: '去系统设置', onPress: () => { void ClearScreenNative.openSystemAdPrivacySettings().catch(error => fail('无法打开系统设置', error)) } },
        ], { tone: 'warning' });
        return;
      }
      const health = await ClearScreenNative.getAccessibilityHealth().catch(() => null);
      if (health && !health.permissions.skip) {
        showAlert('还差一步：开启自动跳过广告', '净屏要靠它在配对弹窗出现时读出配对码。开启后重新进入本页，按提示连接；连上后会自动检查。', [
          { text: '取消', style: 'cancel' },
          { text: '去开启', onPress: openAccessibility },
        ], { tone: 'warning' });
        return;
      }
      await ClearScreenNative.startAdbAutoPair();
      pendingInspect.current = true;
      showAlert('去系统里点两下', '现在净屏会自动读出配对码，不用抄。请在系统设置里打开「开发者选项」→「无线调试」，点亮开关，再点「使用配对码配对设备」；配对弹窗出现后净屏会自己连上。连好后回到净屏，会自动开始检查。', [
        { text: '稍后', style: 'cancel' },
        { text: '打开系统设置', onPress: () => { void ClearScreenNative.openDeveloperOptions().catch(error => fail('无法打开系统设置', error)) } },
      ], { tone: 'info' });
    } catch (error) {
      fail('无法开始配对', error);
    } finally {
      setBusy('');
    }
  };
  const askToConnect = () => {
    showAlert('先让净屏连上这台手机', '不用电脑，也不用数据线：打开「无线调试」，用配对码连一次，之后就能在这里检查、打开这些开关。', [
      { text: '取消', style: 'cancel' },
      { text: '现在连上', onPress: () => { void startPhonePairing() } },
    ], { tone: 'warning' });
  };
  const requireAccess = () => {
    if (connected) return true;
    askToConnect();
    return false;
  };
  const inspect = async () => {
    if (busy) return;
    setBusy('targets');
    try {
      // Re-read the channel first: the cached value can be stale after the
      // system drops the wireless debugging session. A failed read is a real
      // failure, not a reason to quietly reuse the old value.
      let current: CleanupAccess;
      try {
        current = await withTimeout(ClearScreenNative.getCleanupAccessStatus(), ACCESS_TIMEOUT_MS);
      } catch (error) {
        fail('检查失败', error);
        void refreshAccess();
        return;
      }
      setAccess(current);
      const ready = current.adbConnected || (current.running && current.granted);
      if (!ready) {
        pendingInspect.current = true;
        askToConnect();
        return;
      }
      const list = await withTimeout(ClearScreenNative.inspectCleanupTargets(), CHECK_TIMEOUT_MS);
      if (guideSeen.current === null) await (guideReady.current ?? Promise.resolve(true));
      setTargets(list);
      setTargetsScanned(true);
    } catch (error) {
      fail('检查失败', error);
      // The channel may have dropped between the status read and the scan:
      // refresh the actual connection state after a failed read.
      void refreshAccess();
    } finally {
      setBusy('');
    }
  };
  // Check automatically on every entry; a connection prompt handles devices that are not ready yet.
  useEffect(() => {
    if (!accessKnown || entryInspectStarted.current) return;
    entryInspectStarted.current = true;
    void inspect();
  }, [accessKnown, inspect]);
  // Pairing was started from this page: run the check as soon as the channel comes back.
  useEffect(() => {
    if (!pendingInspect.current || !connected) return;
    pendingInspect.current = false;
    void inspect();
  }, [connected]);
  const changeTarget = (target: CleanupTarget) => {
    if (busy) return;
    // First switch tap also counts as first use: explain before changing anything.
    if (guideSeen.current !== true) { showSwitchGuide(); return; }
    if (!requireAccess()) return;
    if (target.state === 'unknown') {
      showAlert('无法确认状态', '系统未提供可靠状态，本次不会更改。', undefined, { tone: 'warning' });
      return;
    }
    const restore = target.state === 'blocked';
    if (restore && !target.canRestore) {
      showAlert('没有恢复记录', '该项目没有净屏保存的原状态，无法自动恢复。', undefined, { tone: 'warning' });
      return;
    }
    showAlert(`${restore ? '恢复' : '关闭'}${target.title}？`, restore
      ? '将按净屏保存的原状态恢复此项目。'
      : '关闭可能影响快应用或锁屏画报等系统功能。原状态仅保存在净屏，清除应用数据或卸载前请先恢复。', [
      { text: '取消', style: 'cancel' },
      { text: restore ? '恢复' : '关闭', onPress: () => { void (async () => {
        try {
          setBusy(target.id);
          const result = await ClearScreenNative.changeCleanupTarget(target.id, restore);
          try { setTargets(await ClearScreenNative.inspectCleanupTargets()) }
          catch { setTargets([]); setTargetsScanned(false) }
          const messages: Record<string, string> = {
            blocked: '已关闭，原状态已保存。', restored: '已恢复原状态。',
            already_blocked: '系统显示已经关闭，未作修改。', already_restored: '系统已处于原状态。',
          };
          showAlert('处理结果', messages[result.result] || '处理结束。', undefined, { tone: 'success' });
        } catch (error) {
          try { setTargets(await ClearScreenNative.inspectCleanupTargets()) } catch { /* keep the last display */ }
          fail('处理失败', error);
        } finally { setBusy('') }
      })() } },
    ], { tone: 'warning' });
  };
  const rows = () => {
    if (!targetsScanned) return null;
    if (!targets.length) return <Card compact style={s.emptyCard}><Text style={s.empty}>未检测到可处理组件</Text></Card>;
    // Keep the previous order while giving every component its own card.
    const ordered = [
      ...targets.filter(item => item.category === 'quick'),
      ...targets.filter(item => item.category === 'ads'),
    ];
    return ordered.map(item => <Card key={item.id} compact style={s.targetCard}>
      <View style={s.targetRow}>
        <View style={s.rowText}>
          <Text style={s.rowTitle}>{item.title}</Text>
          <Text style={s.packageName} numberOfLines={1}>{item.packageName}</Text>
          <Text style={s.rowHint}>{stateHint(item)}</Text>
        </View>
        {item.state !== 'absent' ? (
          <View style={busy || item.state === 'unknown' ? s.toggleBusy : undefined} pointerEvents={busy || item.state === 'unknown' ? 'none' : 'auto'}>
            <Toggle compact value={item.state === 'blocked'} unknown={item.state === 'unknown'} onChange={() => changeTarget(item)} />
          </View>
        ) : null}
      </View>
    </Card>);
  };
  // Show the scanned allowlist size separately from packages confirmed present.
  const presentCount = targets.filter(item => item.state === 'active' || item.state === 'blocked').length;
  const blockedCount = targets.filter(item => item.state === 'blocked').length;
  return (
    <Background>
      <ScrollView contentContainerStyle={s.page} showsVerticalScrollIndicator={false}>
        <TopBar compact title="快应用与系统广告组件" onBack={onBack} />
        {targetsScanned && targets.length ? (
          <Text style={s.result}>{t('已检查 {checked} 个目标，确认安装 {installed} 个，其中 {disabled} 个已停用。', { checked: targets.length, installed: presentCount, disabled: blockedCount })}</Text>
        ) : null}
        {rows()}
      </ScrollView>
    </Background>
  );
}

/** Say what the switch means for this component: on means 净屏 stopped it. */
function stateHint(item: CleanupTarget) {
  if (item.state === 'blocked') return '开：已停用';
  if (item.state === 'active') return '关：正常运行';
  if (item.state === 'absent') return '未安装';
  return '状态读不到，暂不能操作';
}

/** Turn native failures into one sentence a user can act on. */
function explainError(error: unknown): string {
  const raw = (error instanceof Error ? error.message : String(error ?? '')).trim();
  if (/隐私|同意/.test(raw)) return '暂时无法完成操作，请重试。';
  if (/无障碍|自动跳过/.test(raw)) return '自动跳过广告没开，净屏读不到系统信息。请在系统设置里开启后再试。';
  if (/没有响应|超时|timeout|timed out/i.test(raw)) return '手机系统命令没有响应，连接可能已经断了。点「现在连上」重连后再试。';
  if (/Shizuku|授权通道|未连接|没有连接|请先启动|请先授予/i.test(raw)) return '还没连上这台手机，所以查不了。点「现在连上」，用无线调试配对一次再试。';
  if (!raw) return '系统没有给出原因，请重试；仍然不行就重连这台手机。';
  return raw;
}

const s = StyleSheet.create({
  page: { paddingHorizontal: 18, paddingBottom: 36 },
  targetCard: { paddingHorizontal: COMPACT_UI.cardPadding, paddingVertical: 8, marginBottom: 12 },
  targetRow: { minHeight: 54, flexDirection: 'row', alignItems: 'center', gap: 10 },
  rowText: { flex: 1 },
  rowTitle: { fontSize: COMPACT_UI.body, fontWeight: '800', color: C.text },
  packageName: { fontSize: COMPACT_UI.caption, color: C.text2, marginTop: 2 },
  rowHint: { fontSize: COMPACT_UI.caption, color: C.text2, marginTop: 3 },
  result: { fontSize: COMPACT_UI.caption, color: C.text2, paddingHorizontal: 6, paddingBottom: 10 },
  toggleBusy: { opacity: 0.45 },
  empty: { paddingVertical: 22, textAlign: 'center', fontSize: COMPACT_UI.body, fontWeight: '700', color: C.text },
  emptyCard: { paddingHorizontal: COMPACT_UI.cardPadding, paddingVertical: 8, marginBottom: 12 },
});
