```bat
"jdk-26.0.2.1+1\bin\javac.exe" -cp "mwave_sdk.jar" -d out ImbalanceTracker.java
xcopy /Y /I nls out\com\imbalancetracker\nls
cd out
"..\jdk-26.0.2.1+1\bin\jar.exe" cf ImbalanceTracker.jar com
cd ..
```

Project layout:

```
<project root>/
├── jdk-26.0.2.1+1/
├── nls/
│   └── strings.properties   <- study text, copied into the jar
├── out/                     <- compiled classes and jar
├── mwave_sdk.jar
├── ImbalanceTracker.java
├── README.md
└── compile.md
```

The `xcopy` step is required: `javac` does not copy `strings.properties`, and the study will fail to load its labels without it. Load `out\ImbalanceTracker.jar` in MotiveWave's extension manager.
