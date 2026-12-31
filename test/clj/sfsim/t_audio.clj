;; Copyright (C) 2026 Jan Wedekind <jan@wedesoft.de>
;; SPDX-License-Identifier: LGPL-3.0-or-later OR EPL-1.0+
;;
;; This source code is licensed under the Eclipse Public License v1.0
;; which you can obtain at https://www.eclipse.org/legal/epl-v10.html

(ns sfsim.t-audio
    (:require
      [malli.dev.pretty :as pretty]
      [malli.instrument :as mi]
      [midje.sweet :refer :all]
      [sfsim.audio :as audio :refer :all]
      [sfsim.physics :as physics]))


(mi/collect! {:ns (all-ns)})
(mi/instrument! {:report (pretty/thrower)})


(defn double-mock
  [value]
  (fn ^double [_ _] (double value)))


(facts "Load Ogg Vorbis audio"
       (load-vorbis "test/clj/sfsim/fixtures/audio/nosuchfile.ogg") => (throws java.io.FileNotFoundException)
       (let [sound (load-vorbis "test/clj/sfsim/fixtures/audio/beep.ogg")]
         (:sfsim.audio/channels sound) => 2
         (:sfsim.audio/sample-rate sound) => 48000
         (:sfsim.audio/samples sound) => 9216
         (.limit (:sfsim.audio/pcm sound)) => (* 9216 2)))


(facts "Trigger music"
       (let [calls         (atom [])
             audio-runtime {::audio/sources {::audio/surrealism-mix 1
                                             ::audio/edge-of-space 2
                                             ::audio/in-silence 3}}
              state         (assoc (make-audio-state)
                                   ::audio/settings {::audio/no-music true}
                                   ::audio/music ::audio/edge-of-space)]
         (with-redefs [physics/get-height (double-mock 200000.0)
                       audio/source-stop (fn [source] (swap! calls conj [:stop source]))
                       audio/set-source-gain (fn [source gain] (swap! calls conj [:gain source gain]))
                       audio/source-play (fn [source] (swap! calls conj [:play source]))]
           (::audio/music (trigger-music state audio-runtime {} nil)) => nil
           @calls => [[:stop 2]]))
       (let [calls         (atom [])
             audio-runtime {::audio/sources {::audio/surrealism-mix 1
                                             ::audio/edge-of-space 2
                                             ::audio/in-silence 3}}
              state         (assoc (make-audio-state)
                                   ::audio/settings {::audio/no-music false}
                                   ::audio/music nil)]
         (with-redefs [physics/get-height (double-mock 99999.0)
                       audio/source-stop (fn [source] (swap! calls conj [:stop source]))
                       audio/set-source-gain (fn [source gain] (swap! calls conj [:gain source gain]))
                       audio/source-play (fn [source] (swap! calls conj [:play source]))]
           (::audio/music (trigger-music state audio-runtime {} nil)) => nil
           @calls => []))
       (let [calls         (atom [])
             audio-runtime {::audio/sources {::audio/surrealism-mix 1
                                             ::audio/edge-of-space 2
                                             ::audio/in-silence 3}}
              state         (assoc (make-audio-state)
                                   ::audio/settings {::audio/no-music false}
                                   ::audio/music nil)]
         (with-redefs [physics/get-height (double-mock 10000.0)
                       audio/source-stop (fn [source] (swap! calls conj [:stop source]))
                       audio/set-source-gain (fn [source gain] (swap! calls conj [:gain source gain]))
                       audio/source-play (fn [source] (swap! calls conj [:play source]))]
           (let [new-state (trigger-music state audio-runtime {} nil)]
             (::audio/music new-state) => ::audio/in-silence
             @calls => [[:gain 3 0.5] [:play 3]]
             (trigger-music new-state audio-runtime {} nil) => new-state
             @calls => [[:gain 3 0.5] [:play 3]])))
       (let [calls         (atom [])
             audio-runtime {::audio/sources {::audio/surrealism-mix 1
                                             ::audio/edge-of-space 2
                                             ::audio/in-silence 3}}
              state         (assoc (make-audio-state)
                                   ::audio/settings {::audio/no-music false}
                                   ::audio/music nil)]
         (with-redefs [physics/get-height (double-mock 100000.0)
                       physics/periapsis (double-mock 6500000.0)
                       audio/source-stop (fn [source] (swap! calls conj [:stop source]))
                       audio/set-source-gain (fn [source gain] (swap! calls conj [:gain source gain]))
                       audio/source-play (fn [source] (swap! calls conj [:play source]))]
           (let [new-state (trigger-music state audio-runtime {} nil)]
             (::audio/music new-state) => ::audio/edge-of-space
             @calls => [[:gain 2 0.5] [:play 2]]
             (trigger-music new-state audio-runtime {} nil) => new-state
             @calls => [[:gain 2 0.5] [:play 2]])))
       (let [calls         (atom [])
             audio-runtime {::audio/sources {::audio/surrealism-mix 1
                                             ::audio/edge-of-space 2
                                             ::audio/in-silence 3}}
              state         (assoc (make-audio-state)
                                   ::audio/settings {::audio/no-music false}
                                   ::audio/music ::audio/edge-of-space)]
         (with-redefs [physics/get-height (double-mock 200000.0)
                       physics/periapsis (double-mock 6538000.0)
                       physics/eccentricity (double-mock 0.5)
                       physics/apoapsis (double-mock 6538000.0)
                       audio/source-stop (fn [source] (swap! calls conj [:stop source]))
                       audio/set-source-gain (fn [source gain] (swap! calls conj [:gain source gain]))
                       audio/source-play (fn [source] (swap! calls conj [:play source]))]
           (::audio/music (trigger-music state audio-runtime {} nil)) => ::audio/surrealism-mix
           @calls => [[:stop 2] [:gain 1 0.5] [:play 1]])))
