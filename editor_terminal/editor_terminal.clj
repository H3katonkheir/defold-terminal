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
               [javafx.scene.control ButtonType ContextMenu Label MenuItem SeparatorMenuItem Tab TabPane TextInputDialog]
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

    (defn- command
      "Process to start. :shell (vector) overrides the default shell; a
      non-blank :startup-command runs inside it and the shell stays open after."
      [{:keys [shell startup-command]}]
      (let [startup (some-> startup-command string/trim not-empty)]
        (cond
          (seq shell) (vec shell)
          windows? (cond-> ["powershell.exe" "-NoLogo"]
                     startup (into ["-NoExit" "-Command" startup]))
          :else (let [sh (or (System/getenv "SHELL") "/bin/bash")]
                  (if startup
                    [sh "-l" "-i" "-c" (str startup "; exec " sh " -l")]
                    [sh "-l"])))))

    ;; endregion

    ;; Every view ever opened, so the JVM shutdown hook can stop their processes.
    (defonce open-views (atom #{}))

    (defonce shutdown-hook
      (doto (Thread. ^Runnable (fn [] (run! #(.close ^TerminalView %) @open-views)))
        (->> (.addShutdownHook (Runtime/getRuntime)))))

    (defn- pty-terminal ^Terminal [^String cwd command columns rows]
      (let [env (doto (HashMap. (System/getenv))
                  (.put "TERM" "xterm-256color")
                  (.put "COLORTERM" "truecolor"))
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
            cmd (command (read-settings))
            view (TerminalView. (reify TerminalFactory
                                  (open [_ columns rows] (pty-terminal cwd cmd columns rows))))]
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
            (when-not (dead? tab)
              (let [restart (doto (javafx.scene.control.Alert. javafx.scene.control.Alert$AlertType/CONFIRMATION
                                                                "Restart the terminal now to use the new startup command?"
                                                                (into-array ButtonType [ButtonType/YES ButtonType/NO]))
                              (.setTitle "Terminal Settings")
                              (.setHeaderText nil)
                              (.initOwner (ui/main-stage)))]
                (.addAll (.getStylesheets (.getDialogPane restart)) (.getStylesheets (ui/main-scene)))
                (when (= ButtonType/YES (.orElse (.showAndWait restart) ButtonType/NO))
                  (start! workspace tab))))))))

    (defn- menu-item ^MenuItem [^String text f]
      (doto (MenuItem. text)
        (.setOnAction (reify EventHandler (handle [_ _] (f))))))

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
        (.setContextMenu tab (ContextMenu.
                               (into-array MenuItem
                                           [(menu-item "Restart Terminal" #(start! workspace tab))
                                            (SeparatorMenuItem.)
                                            (menu-item "Terminal Settings..." #(show-settings! workspace tab))])))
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
