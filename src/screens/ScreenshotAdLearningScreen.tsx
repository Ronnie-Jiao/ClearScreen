import React, {useEffect, useMemo, useRef, useState} from 'react';
import { FlatList, Pressable, ScrollView, StyleSheet, View } from 'react-native';
import { Text, TextInput } from '../components/AppText';
import {AppItem} from '../data';
import {AppIcon, Background, Card, TopBar} from '../components/UI';
import {ClearScreenNative} from '../native/ClearScreenNative';
import {C} from '../theme';

type Props = {
  apps: AppItem[];
  initialCopy: {title: string; subtitle: string; control: string};
  onBack: () => void;
  onSave: (appId: string, title: string, subtitle: string, control: string) => Promise<void>;
};

export default function ScreenshotAdLearningScreen({apps, initialCopy, onBack, onSave}: Props) {
  const [query, setQuery] = useState('');
  const [app, setApp] = useState<AppItem>();
  const [selected, setSelected] = useState(true);
  const [title, setTitle] = useState(initialCopy.title);
  const [subtitle, setSubtitle] = useState(initialCopy.subtitle);
  const [control, setControl] = useState(initialCopy.control);
  const [busy, setBusy] = useState<'pick' | 'save'>();
  const [feedback, setFeedback] = useState('');
  const running = useRef(false);
  const mounted = useRef(true);
  useEffect(() => {
    mounted.current = true;
    return () => { mounted.current = false; };
  }, []);
  const filteredApps = useMemo(() => {
    const term = query.trim().toLowerCase();
    return apps.filter(item => item.name.toLowerCase().includes(term) ||
      (item.packageName || item.id).toLowerCase().includes(term));
  }, [apps, query]);

  async function pickScreenshot() {
    if (running.current) return;
    running.current = true;
    setBusy('pick');
    setFeedback('');
    try {
      const copy = await ClearScreenNative.pickAdScreenshot();
      if (!mounted.current || !copy) return;
      setSelected(true);
      setTitle(copy.title);
      setSubtitle(copy.subtitle);
      setControl(copy.control);
      if (!copy.title || !copy.subtitle) setFeedback('未识别到两条完整文案，请补填或更换截图。');
    } catch (error) {
      if (mounted.current) setFeedback(error instanceof Error ? error.message : '无法读取截图');
    } finally {
      running.current = false;
      if (mounted.current) setBusy(undefined);
    }
  }

  async function chooseApp(item: AppItem) {
    setApp(item);
    if (!title.trim() || !subtitle.trim() || running.current) {
      setFeedback('未识别到两条完整文案，请补填或更换截图。');
      return;
    }
    running.current = true;
    setBusy('save');
    try {
      await onSave(item.packageName || item.id, title, subtitle, control);
      if (mounted.current) onBack();
    } catch (error) {
      if (mounted.current) setFeedback(error instanceof Error ? error.message : '规则保存失败');
    } finally {
      running.current = false;
      if (mounted.current) setBusy(undefined);
    }
  }

  async function saveRule() {
    if (!app || running.current || !selected || !title.trim() || !subtitle.trim()) return;
    running.current = true;
    setBusy('save');
    setFeedback('');
    try {
      await onSave(app.packageName || app.id, title, subtitle, control);
      if (mounted.current) onBack();
    } catch (error) {
      if (mounted.current) setFeedback(error instanceof Error ? error.message : '规则保存失败');
    } finally {
      running.current = false;
      if (mounted.current) setBusy(undefined);
    }
  }

  if (!app) return <Background>
    <View style={styles.page}>
      <TopBar compact title="选择应用" onBack={onBack}/>
      <Text style={styles.feedback}>选择截图所属的应用</Text>
      <TextInput accessibilityLabel="搜索应用" placeholder="搜索应用" placeholderTextColor={C.text2}
        autoCorrect={false} value={query} onChangeText={setQuery} style={styles.input}/>
      <FlatList data={filteredApps} keyExtractor={item => item.id} keyboardShouldPersistTaps="handled"
        style={styles.list} ListEmptyComponent={<Text style={styles.feedback}>没有找到应用</Text>}
        renderItem={({item}) => <Pressable accessibilityRole="button" onPress={() => void chooseApp(item)} style={styles.appRow}>
          <AppIcon source={item.icon} size={36}/>
          <Text style={styles.appName} numberOfLines={1}>{item.name}</Text>
        </Pressable>}/>
    </View>
  </Background>;

  const canSave = selected && Boolean(title.trim()) && Boolean(subtitle.trim()) && !busy;
  return <Background>
    <ScrollView contentContainerStyle={styles.page} keyboardShouldPersistTaps="handled" keyboardDismissMode="on-drag">
      <TopBar compact title="截图学习" onBack={onBack}/>
      <Card compact style={styles.card}>
        <View style={styles.selectedApp}>
          <AppIcon source={app.icon} size={36}/>
          <Text style={styles.appName} numberOfLines={1}>{app.name}</Text>
          <Pressable accessibilityRole="button" disabled={Boolean(busy)} hitSlop={8} onPress={() => setApp(undefined)}>
            <Text style={styles.action}>更换应用</Text>
          </Pressable>
        </View>
        <Pressable accessibilityRole="button" disabled={Boolean(busy)} onPress={() => void pickScreenshot()} style={styles.pick}>
          <Text style={styles.action}>{busy === 'pick' ? '读取中…' : selected ? '更换截图' : '选择截图'}</Text>
        </Pressable>
        {selected ? <>
          <Text style={styles.feedback}>{control ? `识别到关闭文字：${control}` : '未识别到关闭文字，将在广告出现时查找关闭按钮。'}</Text>
          <Text style={styles.label}>广告标题</Text>
          <TextInput accessibilityLabel="广告标题" editable={!busy} maxLength={100} value={title}
            onChangeText={setTitle} multiline style={[styles.input, styles.copyInput]}/>
          <Text style={styles.label}>广告副标题</Text>
          <TextInput accessibilityLabel="广告副标题" editable={!busy} maxLength={100} value={subtitle}
            onChangeText={setSubtitle} multiline style={[styles.input, styles.copyInput]}/>
        </> : null}
        {feedback ? <Text accessibilityLiveRegion="polite" style={styles.feedback}>{feedback}</Text> : null}
        {selected ? <Pressable accessibilityRole="button" accessibilityState={{disabled: !canSave}} disabled={!canSave}
          onPress={() => void saveRule()} style={[styles.save, !canSave && styles.disabled]}>
          <Text style={styles.saveLabel}>{busy === 'save' ? '保存中…' : '保存规则'}</Text>
        </Pressable> : null}
      </Card>
    </ScrollView>
  </Background>;
}

const styles = StyleSheet.create({
  page:{flexGrow:1,paddingHorizontal:18,paddingBottom:30},
  list:{flex:1,backgroundColor:'#FFFFFF',borderRadius:12,marginTop:12,paddingHorizontal:12},
  appRow:{minHeight:53,flexDirection:'row',alignItems:'center',gap:10,borderBottomWidth:1,borderBottomColor:C.line},
  selectedApp:{flexDirection:'row',alignItems:'center',gap:10,marginBottom:12},
  appName:{flex:1,color:C.text,fontSize:15,fontWeight:'700'},
  card:{padding:14},
  pick:{minHeight:44,borderRadius:10,alignItems:'center',justifyContent:'center',backgroundColor:'#EAF4FF'},
  action:{color:C.blue,fontSize:14,fontWeight:'700'},
  label:{marginTop:14,marginBottom:6,color:C.text,fontSize:13,fontWeight:'700'},
  input:{minHeight:44,paddingHorizontal:12,paddingVertical:8,backgroundColor:'#F2F7FB',color:C.text,borderRadius:10,fontSize:14},
  copyInput:{minHeight:48,textAlignVertical:'top'},
  feedback:{marginTop:10,color:C.text2,fontSize:13,lineHeight:19},
  save:{minHeight:44,marginTop:16,alignItems:'center',justifyContent:'center',borderRadius:10,backgroundColor:C.blue},
  disabled:{opacity:0.5},
  saveLabel:{color:'#FFFFFF',fontSize:14,fontWeight:'800'},
});
