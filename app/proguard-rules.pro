# 릴리스 빌드에서 난독화/축소(isMinifyEnabled)를 켤 때 쓰는 규칙이다.
# 릴리스 빌드에서 minify 가 켜져 있어 적용된다. 규칙을 바꾸면 releaseTest 로 전체 기능을 점검한다.

# Gson 이 필드 이름으로 읽고 쓰는 저장 데이터 모델 (공연, 이펙트 패턴, 세트, 분석 결과, 프로젝트 목록 등)
-keepattributes Signature, *Annotation*, EnclosingMethod, InnerClasses
-keep class com.efxcreator.model.** { *; }
# music 패키지는 분석기·생성기 코드가 대부분이라 통째로 두지 않는다. Gson 이 읽고 쓰는 분석 결과·세트 모델의
# 필드 이름과 생성자만 지키고, 쓰이지 않는 클래스·메서드는 줄이고 이름은 바꿔도 된다.
-keepclassmembers class com.efxcreator.music.** { <fields>; <init>(...); }
# data 패키지에서 Gson 이 다루는 것은 저장 파일 묶음(Store)뿐이다 (저장소 클래스 자체는 지킬 필요 없다)
-keepclassmembers class com.efxcreator.data.**$Store { <fields>; <init>(...); }

# LightStick SDK (자체 consumer rules 가 비어 있어 앱에서 유지한다)
-keep class com.lightstick.** { *; }

# SDK 가 컴파일 때만 쓰는 @Parcelize 어노테이션 클래스는 AAR 에 들어 있지 않다 (실행 중에는 쓰이지 않으므로 경고만 무시한다)
-dontwarn kotlinx.parcelize.**

# 릴리스에서는 Log.v/d/i 호출을 제거한다 (프로젝트 이름, 파일 경로, 기기 MAC 주소 등이 로그에 남지 않게 한다). 경고/오류(Log.w/e)는 남긴다.
# 앱과 SDK 코드 모두에 적용된다.
-assumenosideeffects class android.util.Log {
    public static int v(...);
    public static int d(...);
    public static int i(...);
}
