// Zyn docs: theme switch, the page list on phones, copy buttons, the "On this page" highlight, and search.
(function () {
  var root = document.documentElement;

  // Light / dark. Without a choice, the system's setting decides.
  var toggle = document.querySelector(".theme-toggle");
  function isDark() {
    var t = root.getAttribute("data-theme");
    return t ? t === "dark" : window.matchMedia("(prefers-color-scheme: dark)").matches;
  }
  toggle.addEventListener("click", function () {
    var next = isDark() ? "light" : "dark";
    root.setAttribute("data-theme", next);
    try { localStorage.setItem("zyn-theme", next); } catch (e) { }
  });

  // The page list, on small screens
  var menu = document.querySelector(".menu-button");
  menu.addEventListener("click", function () {
    var open = document.body.classList.toggle("menu-open");
    menu.setAttribute("aria-expanded", open ? "true" : "false");
  });
  document.addEventListener("click", function (e) {
    if (document.body.classList.contains("menu-open") && !e.target.closest(".sidebar") && !e.target.closest(".menu-button")) {
      document.body.classList.remove("menu-open");
      menu.setAttribute("aria-expanded", "false");
    }
  });
  var current = document.querySelector(".sidebar a.current");
  if (current && current.scrollIntoView) current.scrollIntoView({ block: "center" });

  // Copy buttons
  document.querySelectorAll(".copy").forEach(function (button) {
    button.addEventListener("click", function () {
      var code = button.parentElement.querySelector("code").innerText;
      function done(ok) {
        button.textContent = ok ? "Copied" : "Press Ctrl+C";
        button.classList.toggle("done", ok);
        setTimeout(function () { button.textContent = "Copy"; button.classList.remove("done"); }, 1600);
      }
      if (navigator.clipboard) {
        navigator.clipboard.writeText(code).then(function () { done(true); }, function () { selectCode(); done(false); });
      } else { selectCode(); done(false); }
      function selectCode() {
        var range = document.createRange();
        range.selectNodeContents(button.parentElement.querySelector("code"));
        var sel = window.getSelection();
        sel.removeAllRanges();
        sel.addRange(range);
      }
    });
  });

  // "On this page": highlight the section being read
  var tocLinks = Array.prototype.slice.call(document.querySelectorAll(".toc a"));
  if (tocLinks.length) {
    var headings = tocLinks.map(function (a) { return document.getElementById(decodeURIComponent(a.hash.slice(1))); });
    var onScroll = function () {
      var active = 0;
      for (var i = 0; i < headings.length; i++) {
        if (headings[i] && headings[i].getBoundingClientRect().top < 120) active = i;
      }
      if (window.innerHeight + window.scrollY >= document.body.scrollHeight - 4) active = headings.length - 1;
      tocLinks.forEach(function (a, i) { a.classList.toggle("active", i === active); });
    };
    window.addEventListener("scroll", onScroll, { passive: true });
    onScroll();
  }

  // Search, over every page's sections (assets/search-index.js)
  var input = document.getElementById("search");
  var box = document.querySelector(".search-results");
  var index = window.ZYN_SEARCH || [];
  var selected = -1;

  function esc(s) {
    return s.replace(/[&<>"']/g, function (c) { return { "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]; });
  }
  function mark(text, words) {
    var out = esc(text);
    words.forEach(function (w) {
      if (!w) return;
      out = out.replace(new RegExp("(" + esc(w).replace(/[.*+?^${}()|[\]\\]/g, "\\$&") + ")", "ig"), "<mark>$1</mark>");
    });
    return out;
  }
  function snippet(text, words) {
    var lower = text.toLowerCase();
    var at = -1;
    words.forEach(function (w) { var i = lower.indexOf(w); if (i >= 0 && (at < 0 || i < at)) at = i; });
    if (at < 0) return text.slice(0, 120) + (text.length > 120 ? "…" : "");
    var start = Math.max(0, at - 40);
    return (start > 0 ? "…" : "") + text.slice(start, start + 140) + (start + 140 < text.length ? "…" : "");
  }
  function search(query) {
    var words = query.toLowerCase().split(/\s+/).filter(Boolean);
    if (!words.length) return [];
    var results = [];
    index.forEach(function (page) {
      page.parts.forEach(function (part) {
        var title = (part.title || page.title).toLowerCase();
        var text = part.text.toLowerCase();
        var score = 0;
        for (var i = 0; i < words.length; i++) {
          var w = words[i];
          var s = 0;
          if (title === w) s += 60;
          else if (title.indexOf(w) === 0) s += 30;
          else if (title.indexOf(w) >= 0) s += 18;
          if (page.title.toLowerCase().indexOf(w) >= 0) s += 6;
          var count = text.split(w).length - 1;
          s += Math.min(count, 6) * 2;
          if (!s) return;
          score += s;
        }
        if (!part.id) score += 2;
        results.push({ page: page, part: part, score: score });
      });
    });
    results.sort(function (a, b) { return b.score - a.score; });
    return results.slice(0, 12).map(function (r) {
      return {
        url: r.page.url + (r.part.id ? "#" + r.part.id : ""),
        title: r.part.title || r.page.title,
        where: r.part.title ? r.page.section + " › " + r.page.title : r.page.section,
        text: snippet(r.part.text, words),
        words: words
      };
    });
  }
  function show() {
    var results = search(input.value);
    selected = results.length ? 0 : -1;
    if (!input.value.trim()) { box.hidden = true; return; }
    box.innerHTML = results.length ? results.map(function (r, i) {
      return '<a href="' + esc(r.url) + '"' + (i === 0 ? ' class="selected"' : "") + '>' +
        '<div class="r-title">' + mark(r.title, r.words) + '</div>' +
        '<div class="r-where">' + esc(r.where) + '</div>' +
        '<div class="r-text">' + mark(r.text, r.words) + '</div></a>';
    }).join("") : '<div class="empty">Nothing found for “' + esc(input.value.trim()) + '”</div>';
    box.hidden = false;
  }
  function move(by) {
    var links = box.querySelectorAll("a");
    if (!links.length) return;
    selected = (selected + by + links.length) % links.length;
    links.forEach(function (a, i) { a.classList.toggle("selected", i === selected); });
    links[selected].scrollIntoView({ block: "nearest" });
  }
  input.addEventListener("input", show);
  input.addEventListener("focus", function () { if (input.value.trim()) show(); });
  input.addEventListener("keydown", function (e) {
    if (e.key === "ArrowDown") { e.preventDefault(); move(1); }
    else if (e.key === "ArrowUp") { e.preventDefault(); move(-1); }
    else if (e.key === "Enter") {
      var link = box.querySelectorAll("a")[selected];
      if (link) { e.preventDefault(); window.location.href = link.getAttribute("href"); box.hidden = true; input.blur(); }
    } else if (e.key === "Escape") { box.hidden = true; input.blur(); }
  });
  document.addEventListener("click", function (e) { if (!e.target.closest(".search")) box.hidden = true; });
  document.addEventListener("keydown", function (e) {
    if (e.key === "/" && document.activeElement !== input && !/INPUT|TEXTAREA/.test(document.activeElement.tagName)) {
      e.preventDefault();
      input.focus();
      input.select();
    }
  });
})();
