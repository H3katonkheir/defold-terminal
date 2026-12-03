;; Defold editor terminal: adds a "Terminal" tab to the editor's bottom tool
;; pane (next to Console) that runs a real terminal (GhosttyFX + pty4j).
;;
;; How it loads: the Defold editor evaluates every .clj file in a project (and
;; in its library dependencies) as an editor plugin. The file must return a
;; function of the workspace. This one copies its jars out of the project or
;; library into build/plugins, puts them on the editor's extension class loader,
;; then compiles the terminal code against them.
;;
;; Uses undocumented editor internals (editor.ui, editor.app-view, ...), checked
;; against Defold 1.14.1. A Defold update may break it; the worst case is a
;; plugin-load error dialog and no tab.

(ns defold-terminal.plugin
  (:require [clojure.java.io :as io]
            [editor.resource :as resource]
            [editor.workspace :as workspace]
            [internal.java :as java])
  (:import [java.io File]))

(def ^:private root "/editor_terminal")

(defn- platform-id
  "GhosttyFX native artifact suffix for the running editor."
  []
  (let [os (.toLowerCase (System/getProperty "os.name"))
        arch (.toLowerCase (System/getProperty "os.arch"))
        os-id (cond (.contains os "win") "windows"
                    (.contains os "mac") "macos"
                    :else "linux")
        arch-id (if (#{"aarch64" "arm64"} arch) "aarch64" "x86_64")]
    (str os-id "-" arch-id)))

(defn- children [workspace proj-path]
  (some-> (workspace/find-resource workspace proj-path) resource/children))

(defn- file-resource? [r]
  (= :file (resource/source-type r)))

(defn- extract!
  "Copies a project or library resource to build/plugins and returns the file.
  Skips the copy when an identical-size file exists: jars already on the class
  path are locked on Windows."
  ^File [workspace r]
  (let [target ^File (workspace/plugin-path workspace (resource/proj-path r))
        bytes (with-open [in (io/input-stream r)] (.readAllBytes in))]
    (when-not (and (.exists target) (= (.length target) (alength bytes)))
      (io/make-parents target)
      (with-open [out (io/output-stream target)] (.write out bytes)))
    target))

(defn- add-jars! [workspace]
  (let [native-suffix (str "ghosttyfx-" (platform-id) "-")
        jars (concat
               (filter #(and (file-resource? %) (= "jar" (resource/ext %)))
                       (children workspace (str root "/lib")))
               (filter #(.startsWith ^String (resource/resource-name %) native-suffix)
                       (children workspace (str root "/lib/native"))))
        loaded (into #{} (map str) (.getURLs java/class-loader))]
    (when (< (count jars) 4)
      (throw (ex-info (str "Missing jars under " root "/lib for platform " (platform-id)) {})))
    (doseq [r jars
            :let [url (.toURL (.toURI (extract! workspace r)))]
            :when (not (loaded (str url)))]
      (.addURL java/class-loader url))))

(defn- extract-icons!
  "Returns {\"grey\" url, \"white\" url} for the tab icons."
  [workspace]
  (into {}
        (for [color ["grey" "white"]
              :let [r (workspace/find-resource workspace (str root "/icons/terminal-" color ".png"))]
              :when r]
          [color (str (.toURI (extract! workspace r)))])))

;; Compiled only after the jars are on the class path, because Clojure
;; resolves imported classes at compile time.
(def ^:private impl-forms
  '[(ns defold-terminal.impl
      (:require [clojure.edn :as edn]
                [clojure.java.io :as io]
                [clojure.string :as string]
                [editor.app-view :as app-view]
                [editor.code.data :as data]
                [editor.ui :as ui]
                [editor.workspace :as workspace])
      (:import [com.pty4j PtyProcess PtyProcessBuilder WinSize]
               [io.github.vlaaad.ghosttyfx Terminal TerminalFactory TerminalLinkMatcher TerminalState$Closed TerminalState$Failed TerminalView]
               [java.io File]
               [java.util HashMap]
               [java.util.concurrent TimeUnit]
               [java.util.function Consumer]
               [java.util.regex MatchResult]
               [javafx.application Platform]
               [javafx.beans.value ChangeListener]
               [javafx.event EventHandler]
               [javafx.scene Node Scene]
               [javafx.scene.control ButtonType ContextMenu Label Menu MenuItem RadioMenuItem SeparatorMenuItem Tab TabPane TextInputDialog ToggleGroup]
               [javafx.scene.input MouseButton MouseEvent]
               [javafx.scene.text Font]))

    (def tab-id "editor-terminal-tab")

    (def windows? (.contains (.toLowerCase (System/getProperty "os.name")) "win"))

    ;; region settings

    ;; Stored next to Defold's own prefs file, per user (all projects).
    (def settings-file
      (io/file (cond
                 windows? (or (System/getenv "APPDATA") (str (System/getProperty "user.home") "/AppData/Roaming"))
                 (.contains (.toLowerCase (System/getProperty "os.name")) "mac") (str (System/getProperty "user.home") "/Library/Preferences")
                 :else (or (System/getenv "XDG_CONFIG_HOME") (str (System/getProperty "user.home") "/.config")))
               "Defold" "editor-terminal.edn"))

    (defn read-settings []
      (try
        (if (.exists ^File settings-file)
          (edn/read-string (slurp settings-file))
          {})
        (catch Throwable e
          (.printStackTrace e)
          {})))

    (defn write-settings! [settings]
      (io/make-parents settings-file)
      (spit settings-file (pr-str settings)))

    ;; endregion

    ;; region shells

    ;; A shell profile: {:id "...", :name "Menu label", :args [exe & args], :env {...}}.

    (defn- existing
      "The first of the paths (strings or Files, nil allowed) that is a file."
      ^File [& paths]
      (some #(when % (let [f (io/file %)] (when (.isFile f) f))) paths))

    (defn- on-path ^File [^String exe]
      (->> (string/split (or (System/getenv "PATH") "") (re-pattern (java.util.regex.Pattern/quote File/pathSeparator)))
           (remove string/blank?)
           (some #(existing (io/file % exe)))))

    (defn- exe-kind
      "How a shell takes a startup command, from its executable's file name."
      [^String exe]
      (case (-> (.getName (io/file exe)) .toLowerCase (string/replace #"\.exe$" ""))
        ("powershell" "pwsh") :powershell
        "cmd" :cmd
        "wsl" :wsl
        "fish" :fish
        :posix))

    (defn- git-bash
      "Git for Windows' bash.exe. Not the bash.exe on PATH: System32\\bash.exe is WSL."
      ^File []
      (let [git (on-path "git.exe")
            env-dir #(some-> (System/getenv %) (io/file "Git"))]
        ;; git.exe is in <Git>\cmd or <Git>\mingw64\bin.
        (some #(some-> % (io/file "bin" "bash.exe") existing)
              [(some-> git .getParentFile .getParentFile)
               (some-> git .getParentFile .getParentFile .getParentFile)
               (env-dir "ProgramFiles")
               (env-dir "ProgramW6432")
               (some-> (System/getenv "LOCALAPPDATA") (io/file "Programs" "Git"))])))

    (defn- wsl-distro?
      "True when WSL has a Linux distribution installed. wsl.exe exists without one."
      [^File wsl]
      (try
        (let [p (.start (doto (ProcessBuilder. ^java.util.List [(.getPath wsl) "--list" "--quiet"])
                          (.redirectErrorStream true)))]
          (.close (.getOutputStream p))
          (if (.waitFor p 5 TimeUnit/SECONDS)
            (and (zero? (.exitValue p))
                 (pos? (alength (.readAllBytes (.getInputStream p)))))
            (do (.destroyForcibly p) false)))
        (catch Throwable _ false)))

    (defn- windows-shells []
      (let [sys32 (io/file (or (System/getenv "SystemRoot") "C:\\Windows") "System32")
            wsl (existing (io/file sys32 "wsl.exe"))
            profile (fn [id name ^File f & args]
                      (when f {:id id :name name :args (into [(.getPath f)] args)}))]
        (filterv some?
                 [(profile "powershell" "Windows PowerShell"
                           (or (on-path "powershell.exe") (existing (io/file sys32 "WindowsPowerShell" "v1.0" "powershell.exe")))
                           "-NoLogo")
                  (profile "pwsh" "PowerShell"
                           (or (on-path "pwsh.exe") (some-> (System/getenv "ProgramFiles") (io/file "PowerShell" "7" "pwsh.exe") existing))
                           "-NoLogo")
                  (profile "cmd" "Command Prompt" (or (existing (System/getenv "ComSpec")) (existing (io/file sys32 "cmd.exe"))))
                  ;; CHERE_INVOKING: a login shell stays in the project folder instead of going to $HOME.
                  (some-> (profile "git-bash" "Git Bash" (git-bash) "-l")
                          (assoc :env {"CHERE_INVOKING" "1"}))
                  (when (and wsl (wsl-distro? wsl))
                    (profile "wsl" "WSL" wsl))])))

    (defn- unix-shells
      "$SHELL first, then the other shells in /etc/shells that exist."
      []
      (let [listed (try
                     (->> (string/split-lines (slurp "/etc/shells"))
                          (map string/trim)
                          (remove #(or (string/blank? %) (string/starts-with? % "#"))))
                     (catch Throwable _ []))
            files (->> (cons (or (System/getenv "SHELL") "/bin/bash") listed)
                       (keep existing)
                       ;; /bin/bash and /usr/bin/bash are often the same file.
                       (reduce (fn [acc ^File f]
                                 (let [canonical (.getCanonicalPath f)]
                                   (if (some #(= canonical (first %)) acc) acc (conj acc [canonical f]))))
                               [])
                       (mapv second))
            names (frequencies (map #(.getName ^File %) files))]
        (mapv (fn [^File f]
                (let [name (.getName f)]
                  {:id (.getPath f)
                   :name (if (< 1 (names name)) (str name " (" (.getPath f) ")") name)
                   :args [(.getPath f) "-l"]}))
              files)))

    (defn- detect-shells
      "Installed shells, the default first."
      []
      (try
        (if windows? (windows-shells) (unix-shells))
        (catch Throwable e
          (.printStackTrace e)
          [])))

    ;; Detected once per plugin load, in the background: the WSL check starts a process.
    (def detected-shells (future (detect-shells)))

    (defn- shells []
      (deref detected-shells 10000 []))

    (defn- custom-shell
      "The :shell vector from the settings file, if any."
      [{:keys [shell]}]
      (when (seq shell)
        {:id "custom" :name (str "Custom (" (first shell) ")") :args (mapv str shell)}))

    (defn- current-shell
      "The shell picked in the Shell menu, else :shell from the settings file,
      else the default (PowerShell on Windows, $SHELL elsewhere)."
      [{:keys [shell-profile] :as settings}]
      (or (when (contains? #{nil "custom"} shell-profile) (custom-shell settings))
          ;; Only a picked shell waits for detection, so the default starts at once.
          (when shell-profile (some #(when (= shell-profile (:id %)) %) (shells)))
          (if windows?
            {:id "powershell" :name "Windows PowerShell" :args ["powershell.exe" "-NoLogo"]}
            (or (first (unix-shells))
                {:id "/bin/sh" :name "sh" :args ["/bin/sh" "-l"]}))))

    (defn- command
      "Process to start for a shell profile. A non-blank startup command runs
      inside the shell, and the shell stays open after it exits."
      [{:keys [args]} startup-command]
      (let [startup (some-> startup-command string/trim not-empty)
            exe (first args)]
        (if-not startup
          args
          (case (exe-kind exe)
            :powershell (into args ["-NoExit" "-Command" startup])
            :cmd (into args ["/K" startup])
            :fish (into args ["-C" startup])
            :wsl (into args ["-e" "sh" "-lic" (str startup "; exec \"${SHELL:-sh}\" -l")])
            ;; $0 is the exe argument after the script. $BASH, when set, is the
            ;; same shell as a POSIX path (Git Bash's $0 is a Windows path).
            :posix (into args ["-i" "-c" (str startup "; exec \"${BASH:-$0}\" -l") exe])))))

    ;; endregion

    ;; Every view ever opened, so the JVM shutdown hook can stop their processes.
    (defonce open-views (atom #{}))

    (defonce shutdown-hook
      (doto (Thread. ^Runnable (fn [] (run! #(.close ^TerminalView %) @open-views)))
        (->> (.addShutdownHook (Runtime/getRuntime)))))

    (defn- pty-terminal ^Terminal [^String cwd command extra-env columns rows]
      (let [env (doto (HashMap. (System/getenv))
                  (.put "TERM" "xterm-256color")
                  (.put "COLORTERM" "truecolor")
                  (.putAll (or extra-env {})))
            ^PtyProcess process (-> (PtyProcessBuilder.)
                                    (.setCommand ^"[Ljava.lang.String;" (into-array String command))
                                    (.setEnvironment env)
                                    (.setDirectory cwd)
                                    (.setInitialColumns (Integer/valueOf (int columns)))
                                    (.setInitialRows (Integer/valueOf (int rows)))
                                    (.setConsole false)
                                    (.setRedirectErrorStream true)
                                    (.setUseWinConPty true)
                                    (.start))]
        (reify Terminal
          (output [_] (.getInputStream process))
          (input [_] (.getOutputStream process))
          (resize [_ columns rows _width-px _height-px]
            (.setWinSize process (WinSize. (int columns) (int rows))))
          (close [_]
            (.destroy process)
            (when-not (.waitFor process 2 TimeUnit/SECONDS)
              (.destroyForcibly process)
              (.waitFor process))))))

    ;; region opening files in the editor

    ;; Group 1: a path with at least one directory (main/player.script,
    ;; ./a/b.lua, C:\x\y.go, /main/main.collection) or a bare file name with a
    ;; Defold or code extension (player.script). Group 2: optional line number.
    (def path-pattern
      #"(?<![\w.\\/-])(/?(?:[A-Za-z]:[/\\])?(?:[\w.-]+[/\\])+[\w.-]+\.\w+|[\w-]+(?:\.[\w-]+)*\.(?:script|gui_script|render_script|editor_script|lua|go|collection|collectionproxy|collectionfactory|factory|gui|atlas|tilesource|tilemap|font|material|vp|fp|glsl|particlefx|sound|label|sprite|model|mesh|project|json|md|clj|appmanifest|render|input_binding|display_profiles|texture_profiles))(?::(\d+))?")

    (defn- global-env []
      (some #(when (= :global (:name %)) (:env %))
            (ui/contexts (ui/main-scene) true)))

    (defn- ->proj-path
      "Turns terminal text into a /-rooted project path, or nil when the path
      points outside the project."
      [workspace ^String path]
      (let [path (string/replace path "\\" "/")
            root (-> ^File (workspace/project-directory workspace) .getCanonicalPath (string/replace "\\" "/"))]
        (cond
          (re-find #"^[A-Za-z]:/" path)
          (when (string/starts-with? (string/lower-case path) (str (string/lower-case root) "/"))
            (subs path (count root)))

          (string/starts-with? path root) (subs path (count root))
          (string/starts-with? path "./") (subs path 1)
          (string/starts-with? path "/") path
          :else (str "/" path))))

    (defn- open-path!
      "Opens a project file in the Defold editor. Returns true when it did."
      [workspace ^String path line]
      (when-let [resource (some->> (->proj-path workspace path) (workspace/find-resource workspace))]
        (let [{:keys [app-view prefs localization project]} (global-env)]
          (app-view/open-resource!
            app-view prefs localization project resource
            (cond-> {}
              line (assoc :cursor-range (data/line-number->CursorRange line))))
          true)))

    (defn- osc8-link-action
      "OSC 8 hyperlinks: file:// URIs inside the project open in Defold, the
      rest go to the default action (browser / OS)."
      ^Consumer [workspace ^Consumer default-action]
      (reify Consumer
        (accept [_ uri]
          (let [^String uri uri
                opened? (try
                          (when (string/starts-with? (string/lower-case uri) "file:")
                            (let [u (java.net.URI. uri)
                                  [_ path-line] (re-find #":(\d+)$" (str (.getPath u)))
                                  [_ frag-line] (some->> (.getFragment u) (re-find #"^L?(\d+)"))
                                  line (some-> (or frag-line path-line) parse-long)
                                  path (cond-> (.getPath u)
                                         path-line (string/replace #":\d+$" "")
                                         true (string/replace #"^/([A-Za-z]:)" "$1"))]
                              (open-path! workspace path line)))
                          (catch Throwable e
                            (.printStackTrace e)
                            false))]
            (when-not opened?
              (.accept default-action uri))))))

    ;; Programs that turn on mouse tracking (Claude Code, vim, htop, ...) get
    ;; every click, so link matchers never fire. Ctrl+click (Cmd+click on macOS)
    ;; is intercepted before that and activates the link under the pointer.
    ;; Uses GhosttyFX private methods (checked against 0.1.237); if they change,
    ;; Ctrl+click passes through to the program.
    (def ^:private link-reflection
      (try
        (let [^Class view-class TerminalView
              cell-hit-class (Class/forName "io.github.vlaaad.ghosttyfx.TerminalSession$CellHit" false (.getClassLoader view-class))
              content-hit (.getDeclaredMethod view-class "contentHit" (into-array Class [MouseEvent]))
              active-link (.getDeclaredMethod view-class "activeLink" (into-array Class [cell-hit-class]))
              ^Class active-link-class (.getReturnType active-link)
              action (.getDeclaredMethod active-link-class "action" (into-array Class []))]
          (run! #(.setAccessible ^java.lang.reflect.Method % true) [content-hit active-link action])
          {:content-hit content-hit :active-link active-link :action action})
        (catch Exception e
          (.printStackTrace e)
          nil)))

    (defn- link-action-at ^Runnable [^TerminalView view ^MouseEvent event]
      (when-let [{:keys [^java.lang.reflect.Method content-hit
                         ^java.lang.reflect.Method active-link
                         ^java.lang.reflect.Method action]} link-reflection]
        (when-let [hit (.invoke content-hit view (object-array [event]))]
          (when-let [link (.invoke active-link view (object-array [hit]))]
            (.invoke action link (object-array 0))))))

    (defn- install-ctrl-click! [^TerminalView view]
      (let [swallowing (volatile! false)]
        (.addEventFilter
          view MouseEvent/ANY
          (reify EventHandler
            (handle [_ event]
              (let [^MouseEvent event event
                    type (.getEventType event)]
                (cond
                  (and (= type MouseEvent/MOUSE_PRESSED)
                       (.isShortcutDown event)
                       (= MouseButton/PRIMARY (.getButton event)))
                  (when-let [action (try (link-action-at view event)
                                         (catch Throwable e (.printStackTrace e) nil))]
                    (vreset! swallowing true)
                    (.consume event)
                    (.run action))

                  @swallowing
                  (do (.consume event)
                      (when (= type MouseEvent/MOUSE_CLICKED)
                        (vreset! swallowing false))))))))))

    ;; endregion

    ;; region tab

    (defn- make-view ^TerminalView [workspace]
      (let [cwd (.getCanonicalPath ^File (workspace/project-directory workspace))
            settings (read-settings)
            shell (current-shell settings)
            cmd (command shell (:startup-command settings))
            view (TerminalView. (reify TerminalFactory
                                  (open [_ columns rows] (pty-terminal cwd cmd (:env shell) columns rows))))]
        (.setFont view (Font/font (if windows? "Consolas" "Monospaced") 13.0))
        (.add (.getLinkMatchers view)
              (TerminalLinkMatcher.
                path-pattern
                (reify Consumer
                  (accept [_ match]
                    (let [^MatchResult match match]
                      (try
                        (open-path! workspace (.group match 1) (some-> (.group match 2) parse-long))
                        (catch Throwable e
                          (.printStackTrace e))))))))
        (.setOsc8LinkAction view (osc8-link-action workspace (.getOsc8LinkAction view)))
        (install-ctrl-click! view)
        (swap! open-views conj view)
        view))

    (defn- dead? [^Tab tab]
      (let [content (.getContent tab)]
        (or (not (instance? TerminalView content))
            (let [state (.getTerminalState ^TerminalView content)]
              (or (instance? TerminalState$Closed state)
                  (instance? TerminalState$Failed state))))))

    (defn- stop! [^Tab tab]
      (let [content (.getContent tab)]
        (when (instance? TerminalView content)
          (.close ^TerminalView content)
          (swap! open-views disj content))))

    (defn- start! [workspace ^Tab tab]
      (stop! tab)
      (let [view (make-view workspace)]
        (.addListener (.terminalStateProperty view)
                      (reify ChangeListener
                        (changed [_ _ _ state]
                          (when (instance? TerminalState$Failed state)
                            (let [^Exception e (.error ^TerminalState$Failed state)]
                              (.printStackTrace e)
                              (Platform/runLater
                                #(when (identical? view (.getContent tab))
                                   (swap! open-views disj view)
                                   (.setContent tab (doto (Label. (str "Terminal failed: " e "\nSelect the tab again or right-click it to restart."))
                                                      (.setWrapText true))))))))))
        (.setContent tab view)
        (Platform/runLater #(.requestFocus view))))

    (defn- offer-restart!
      "After a settings change: a running terminal restarts if the user agrees."
      [workspace ^Tab tab ^String what]
      (when-not (dead? tab)
        (let [restart (doto (javafx.scene.control.Alert. javafx.scene.control.Alert$AlertType/CONFIRMATION
                                                          (str "Restart the terminal now to use " what "?")
                                                          (into-array ButtonType [ButtonType/YES ButtonType/NO]))
                        (.setTitle "Terminal Settings")
                        (.setHeaderText nil)
                        (.initOwner (ui/main-stage)))]
          (.addAll (.getStylesheets (.getDialogPane restart)) (.getStylesheets (ui/main-scene)))
          (when (= ButtonType/YES (.orElse (.showAndWait restart) ButtonType/NO))
            (start! workspace tab)))))

    (defn- show-settings! [workspace ^Tab tab]
      (let [current (read-settings)
            dialog (doto (TextInputDialog. (or (:startup-command current) ""))
                     (.setTitle "Terminal Settings")
                     (.setHeaderText "Startup command, run in the terminal's shell when it starts.\nLeave empty to start a plain shell. Applies on the next (re)start.")
                     (.setContentText "Startup command:")
                     (.initOwner (ui/main-stage)))]
        (.addAll (.getStylesheets (.getDialogPane dialog)) (.getStylesheets (ui/main-scene)))
        (.setPrefWidth (.getEditor dialog) 360.0)
        (let [result (.showAndWait dialog)]
          (when (.isPresent result)
            (write-settings! (assoc current :startup-command (string/trim (.get result))))
            (offer-restart! workspace tab "the new startup command")))))

    (defn- menu-item ^MenuItem [^String text f]
      (doto (MenuItem. text)
        (.setOnAction (reify EventHandler (handle [_ _] (f))))))

    (defn- pick-shell! [workspace ^Tab tab {:keys [id name]}]
      (let [settings (read-settings)]
        (when-not (= id (:id (current-shell settings)))
          (write-settings! (assoc settings :shell-profile id))
          (offer-restart! workspace tab name))))

    (defn- refresh-shell-menu!
      "Fills the Shell submenu: detected shells, then the settings file's :shell."
      [workspace ^Tab tab ^Menu menu]
      (let [settings (read-settings)
            current (:id (current-shell settings))
            group (ToggleGroup.)
            profiles (cond-> (shells)
                       (custom-shell settings) (conj (custom-shell settings)))]
        (.setAll (.getItems menu)
                 ^java.util.Collection
                 (mapv (fn [profile]
                         (doto (RadioMenuItem. ^String (:name profile))
                           (.setToggleGroup group)
                           (.setSelected (= current (:id profile)))
                           (.setOnAction (reify EventHandler (handle [_ _] (pick-shell! workspace tab profile))))))
                       profiles))))

    ;; The stylesheet added by the previous load, removed on plugin reload.
    (defonce stylesheet-url (atom nil))

    (defn- install-stylesheet! [^Scene scene icons]
      (when (= 2 (count icons))
        (let [css (str "#tool-tabs #" tab-id " { -fx-background-image: url(\"" (icons "grey") "\"); }\n"
                       "#tool-tabs #" tab-id ":selected, #tool-tabs #" tab-id ":hover { -fx-background-image: url(\"" (icons "white") "\"); }\n")
              url (str "data:text/css;base64,"
                       (.encodeToString (java.util.Base64/getEncoder) (.getBytes css "UTF-8")))
              sheets (.getStylesheets scene)]
          (some->> @stylesheet-url (.remove sheets))
          (.add sheets url)
          (reset! stylesheet-url url))))

    (defn- install-tab! [workspace ^TabPane tool-tabs icons]
      ;; Plugin reload: drop the tab left by the previous version.
      (doseq [^Tab old (filterv #(= tab-id (.getId ^Tab %)) (.getTabs tool-tabs))]
        (stop! old)
        (.remove (.getTabs tool-tabs) old))
      (install-stylesheet! (.getScene tool-tabs) icons)
      (let [tab (doto (Tab. "Terminal")
                  (.setId tab-id)
                  (.setClosable false)
                  (.setContent (Label. "Select this tab to start the terminal.")))]
        ;; Same padding and icon placement as the built-in tool tabs.
        (.add (.getStyleClass tab) "console-tab-base")
        (let [shell-menu (Menu. "Shell")]
          (.setContextMenu tab (doto (ContextMenu.
                                       (into-array MenuItem
                                                   [(menu-item "Restart Terminal" #(start! workspace tab))
                                                    shell-menu
                                                    (SeparatorMenuItem.)
                                                    (menu-item "Terminal Settings..." #(show-settings! workspace tab))]))
                                 ;; Rebuilt on each open: the settings file may have changed.
                                 (.setOnShowing (reify EventHandler
                                                  (handle [_ _] (refresh-shell-menu! workspace tab shell-menu)))))))
        (.addListener (.selectedProperty tab)
                      (reify ChangeListener
                        (changed [_ _ _ selected]
                          (when selected
                            (if (dead? tab)
                              (start! workspace tab)
                              (Platform/runLater #(.requestFocus ^Node (.getContent tab))))))))
        (.add (.getTabs tool-tabs) tab)))

    (defn install!
      "Waits for the project window (plugins load before it exists), then adds the tab."
      [workspace icons]
      (future
        (try
          (loop [attempt 0]
            (let [tool-tabs (some-> (ui/main-scene) (.lookup "#tool-tabs"))]
              (cond
                (instance? TabPane tool-tabs) (ui/run-later (install-tab! workspace tool-tabs icons))
                (< attempt 600) (do (Thread/sleep 500) (recur (inc attempt))))))
          (catch Throwable e
            (.printStackTrace e)))))

    ;; endregion
    ])

(fn [workspace]
  (add-jars! workspace)
  (let [icons (extract-icons! workspace)]
    (with-bindings {clojure.lang.Compiler/LOADER java/class-loader
                    #'*ns* *ns*}
      (run! eval impl-forms))
    ((resolve 'defold-terminal.impl/install!) workspace icons)))
