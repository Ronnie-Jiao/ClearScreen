import React, { useContext, useEffect, useRef } from 'react';
import { Animated, Easing, Image, ImageBackground, ImageResizeMode, ImageSourcePropType, Pressable, StyleSheet, View } from 'react-native';
import { Text } from './AppText';
import { LinearGradient } from 'expo-linear-gradient';
import { Ionicons } from '@expo/vector-icons';
import { C, COMPACT_UI, R } from '../theme';
import { translateText } from '../i18nCore';
import { useLanguage } from '../i18n';
import { LOGO, UI_BACKGROUND, FONT_TAGLINE } from '../assets';
import { ScreenInsetsContext, SCREEN_TOP_GAP } from './ScreenInsets';

export function Background({children,backgroundSource=UI_BACKGROUND,resizeMode='stretch'}:{children:React.ReactNode;backgroundSource?:ImageSourcePropType;resizeMode?:ImageResizeMode}){
  const {top}=useContext(ScreenInsetsContext);
  return <ImageBackground source={backgroundSource} resizeMode={resizeMode} style={[styles.root,{paddingTop:top+SCREEN_TOP_GAP}]} imageStyle={styles.backgroundImage}>
    {children}
  </ImageBackground>;
}

export function Card({children,style,compact=false}:{children:React.ReactNode;style?:any;compact?:boolean}){
  return <View style={[styles.card,compact&&styles.cardCompact,style]}>{children}</View>;
}

/** Drives both the knob travel and the track colour; no static on/off images are swapped. */
function useSwitchMotion(value:boolean,unknown:boolean,compact:boolean){
 const travel=compact?16:20;
 const progress=useRef(new Animated.Value(value&&!unknown?1:0)).current;
 useEffect(()=>{
  Animated.timing(progress,{toValue:value&&!unknown?1:0,duration:200,easing:Easing.out(Easing.cubic),useNativeDriver:false}).start();
 },[value,unknown,progress]);
 return {
  progress,
  travel,
  trackColor:progress.interpolate({inputRange:[0,1],outputRange:[unknown?'#D8DEE8':C.graySwitch,C.blue]}),
 };
}

export function Toggle({value,onChange,compact=false,unknown=false,accessibilityLabel}:{value:boolean;onChange?:()=>void;compact?:boolean;unknown?:boolean;accessibilityLabel?:string}){
 const {progress,travel,trackColor}=useSwitchMotion(value,unknown,compact);
 return <Pressable accessibilityRole="switch" accessibilityLabel={typeof accessibilityLabel==='string'?translateText(accessibilityLabel):accessibilityLabel} accessibilityState={{checked:value}} accessibilityValue={unknown?{text:translateText('未知')}:undefined} hitSlop={compact?{top:11,bottom:11,left:3,right:3}:undefined} onPress={onChange}>
  <Animated.View style={[styles.toggle,compact&&styles.toggleCompact,unknown&&styles.toggleUnknown,{backgroundColor:trackColor}]}>
   <Animated.View style={[styles.knob,compact&&styles.knobCompact,unknown&&styles.knobUnknown,{transform:[{translateX:progress.interpolate({inputRange:[0,1],outputRange:[0,travel]})}]}]}/>
  </Animated.View>
 </Pressable>;
}

export function SwitchIndicator({value,compact=false}:{value:boolean;compact?:boolean}){
 const {progress,travel,trackColor}=useSwitchMotion(value,false,compact);
 return <Animated.View pointerEvents="none" accessible={false} style={[styles.toggle,compact&&styles.toggleCompact,{backgroundColor:trackColor}]}>
  <Animated.View style={[styles.knob,compact&&styles.knobCompact,{transform:[{translateX:progress.interpolate({inputRange:[0,1],outputRange:[0,travel]})}]}]}/>
 </Animated.View>;
}

export function Badge({children,green=true,compact=false}:{children:React.ReactNode;green?:boolean;compact?:boolean}){
  return <View style={[styles.badge,compact&&styles.badgeCompact,!green&&{backgroundColor:'#EDF1F6'}]}><Text style={[styles.badgeText,compact&&styles.badgeTextCompact,!green&&{color:'#7186A3'}]}>{children}</Text></View>;
}

export function AppIcon({source,size=56}:{source:ImageSourcePropType;size?:number}){
  return <Image source={source} style={{width:size,height:size,borderRadius:size*.23}} resizeMode="cover"/>;
}

export function SquareIcon({symbol,iconName,tone='blue',size=52}:{symbol:string;iconName?:keyof typeof Ionicons.glyphMap;tone?:'blue'|'green'|'purple'|'red';size?:number}){
  const bg={blue:'#DCEEFF',green:'#D8FAEA',purple:'#ECE8FF',red:'#FFE6EA'}[tone];
  const color={blue:C.blue,green:C.green,purple:C.purple,red:C.red}[tone];
  const iconBySymbol:Record<string,keyof typeof Ionicons.glyphMap>={
    '↗':'globe-outline',S:'globe-outline','≫':'scan-outline','▦':'grid-outline','□':'square-outline','✦':'sparkles-outline',
  };
  return <View style={[styles.square,{width:size,height:size,borderRadius:size*.28,backgroundColor:bg}]}><Ionicons name={iconName||iconBySymbol[symbol]||'apps-outline'} size={size*.43} color={color}/></View>;
}

export function BrandHeader({title='净屏',tagline=false,action,compact=false,smallText=false}:{title?:string;tagline?:boolean;action?:React.ReactNode;compact?:boolean;smallText?:boolean}){
  const language=useLanguage();
  return <View style={[styles.brandRow,compact&&styles.brandRowCompact]}>
    <Image source={LOGO} style={[styles.brandLogo,compact&&styles.brandLogoCompact]}/>
    <View style={{flex:1}}><Text style={[styles.brandTitle,compact&&styles.brandTitleCompact,smallText&&styles.brandTitleSmall]}>{title}</Text>{language==='zh'?<Text style={[styles.brandEnglish,compact&&styles.brandEnglishCompact,smallText&&styles.brandEnglishSmall]}>Clear<Text style={{color:C.teal}}>Screen</Text></Text>:null}</View>
    {action}
    {tagline?<Text style={styles.tagline}>净化屏幕{`\n`}畅享生活</Text>:null}
  </View>;
}

export function TopBar({title,onBack,compact=false,action}:{title:string;onBack:()=>void;compact?:boolean;action?:React.ReactNode}){
  return <View style={[styles.topbar,compact&&styles.topbarCompact]}>
    <Pressable accessibilityRole="button" onPress={onBack} hitSlop={16} style={styles.backButton}><Ionicons name="chevron-back" size={compact?22:27} color={C.navy}/></Pressable>
    <View style={{width:action?88:36,alignItems:'flex-end'}}>{action}</View>
    <View pointerEvents="none" style={styles.topTitleWrap}><Text numberOfLines={1} style={[styles.topTitle,compact&&styles.topTitleCompact]}>{title}</Text></View>
  </View>;
}

export function PrimaryButton({title,onPress,compact=false}:{title:string;onPress:()=>void;compact?:boolean}){
  return <Pressable onPress={onPress}><LinearGradient colors={['#0D69F5','#15A4EA']} start={{x:0,y:0}} end={{x:1,y:0}} style={[styles.primary,compact&&styles.primaryCompact]}><Text style={[styles.primaryText,compact&&styles.primaryTextCompact]}>{title}</Text></LinearGradient></Pressable>;
}

export function SectionTitle({title}:{title:string}){return <Text style={styles.sectionTitle}>{title}</Text>}
export function Chevron({compact=false}:{compact?:boolean}){return <Ionicons name="chevron-forward" size={compact?18:22} color={C.text2}/>}

const styles=StyleSheet.create({
  root:{flex:1,backgroundColor:C.bg,overflow:'hidden',paddingBottom:0},backgroundImage:StyleSheet.absoluteFillObject,
  card:{backgroundColor:'rgba(255,255,255,0.96)',borderRadius:R.lg,borderWidth:1,borderColor:'rgba(255,255,255,0.98)',shadowColor:'#4A7EA2',shadowOpacity:.10,shadowRadius:18,shadowOffset:{width:0,height:8},elevation:3},
  cardCompact:{borderRadius:COMPACT_UI.cardRadius},
  toggle:{width:50,height:30,borderRadius:16,backgroundColor:C.graySwitch,padding:3,justifyContent:'center'},toggleCompact:{width:42,height:26,borderRadius:14},
  toggleUnknown:{borderWidth:1,borderColor:'#B9C4D2'},
  knob:{width:24,height:24,borderRadius:12,alignSelf:'flex-start',backgroundColor:'#fff',shadowColor:'#243B55',shadowOpacity:.14,shadowRadius:4,shadowOffset:{width:0,height:1}},knobCompact:{width:20,height:20,borderRadius:10},
  knobUnknown:{backgroundColor:'#F4F7FB',borderWidth:1,borderColor:'#C7D1DD'},
  badge:{alignSelf:'flex-start',backgroundColor:C.greenBg,borderRadius:20,paddingHorizontal:13,paddingVertical:6},
  badgeText:{fontSize:14,fontWeight:'800',color:C.green},
  badgeCompact:{paddingHorizontal:8,paddingVertical:3,borderRadius:12},badgeTextCompact:{fontSize:COMPACT_UI.caption,lineHeight:16},
  square:{alignItems:'center',justifyContent:'center'},
  brandRow:{flexDirection:'row',alignItems:'center',gap:12,marginBottom:14,minHeight:72}, brandRowCompact:{gap:9,marginBottom:10,minHeight:72}, brandLogo:{width:68,height:68},brandLogoCompact:{width:68,height:68},
  brandTitle:{fontSize:32,fontWeight:'900',color:C.navy,letterSpacing:-.8,lineHeight:36},brandTitleCompact:{fontSize:25,letterSpacing:-.5,lineHeight:29},brandTitleSmall:{fontSize:28,letterSpacing:-.7,lineHeight:32},brandEnglish:{fontSize:16,fontWeight:'900',color:C.navy},brandEnglishCompact:{fontSize:13},brandEnglishSmall:{fontSize:14},
  tagline:{fontFamily:FONT_TAGLINE,fontSize:17,lineHeight:24,color:C.blue,textAlign:'center'},
  topbar:{height:66,flexDirection:'row',alignItems:'center',justifyContent:'space-between',marginBottom:12},backButton:{width:40,height:44,justifyContent:'center',alignItems:'flex-start'},topTitleWrap:{position:'absolute',left:0,right:0,top:0,bottom:0,alignItems:'center',justifyContent:'center',paddingHorizontal:44},topTitle:{fontSize:25,fontWeight:'900',color:C.navy,textAlign:'center'},
  topbarCompact:{height:50,marginBottom:10},topTitleCompact:{fontSize:COMPACT_UI.title},
  primary:{height:60,borderRadius:20,alignItems:'center',justifyContent:'center'},primaryText:{color:'#fff',fontSize:20,fontWeight:'900'},
  primaryCompact:{height:'auto',minHeight:COMPACT_UI.buttonHeight,paddingVertical:10,paddingHorizontal:14,borderRadius:14},primaryTextCompact:{fontSize:COMPACT_UI.body,lineHeight:20,fontWeight:'800'},
  sectionTitle:{fontSize:16,fontWeight:'900',color:C.text2,paddingVertical:10},
});
