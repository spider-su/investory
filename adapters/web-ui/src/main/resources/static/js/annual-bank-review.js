(() => {
  const form = document.getElementById("bank-bulk-actions");
  if (!form) return;

  const boxes = [...document.querySelectorAll("[form='bank-bulk-actions'][name='selected']")];
  const everyKey = form.dataset.filtered.split(",").filter(Boolean);
  const selected = new Set();
  const extra = document.getElementById("bank-off-page-selection");
  const count = document.getElementById("bank-selection-count");
  const original = document.getElementById("bank-related-row");
  const originalSearch = document.getElementById("bank-original-search");

  function refresh() {
    const onPage = new Set(boxes.map(box => box.value));
    boxes.forEach(box => { box.checked = selected.has(box.value); });
    extra.replaceChildren(...[...selected].filter(key => !onPage.has(key)).map(key => {
      const input = document.createElement("input");
      input.type = "hidden";
      input.name = "selected";
      input.value = key;
      return input;
    }));
    count.textContent = `${selected.size} selected`;
  }

  function choose(keys) {
    selected.clear();
    keys.forEach(key => selected.add(key));
    refresh();
  }

  boxes.forEach(box => box.addEventListener("change", () => {
    if (box.checked) selected.add(box.value);
    else selected.delete(box.value);
    refresh();
  }));
  const selectAll = document.getElementById("bank-select-filtered");
  const clearSelection = document.getElementById("bank-clear-selection");
  selectAll.addEventListener("click", () => choose(everyKey));
  clearSelection.addEventListener("click", () => choose([]));
  selectAll.disabled = false;
  clearSelection.disabled = false;
  originalSearch.addEventListener("input", () => {
    const option = [...document.getElementById("bank-originals").options]
      .find(candidate => candidate.value === originalSearch.value);
    original.value = option?.dataset.key ?? "";
  });
  document.querySelectorAll("[data-bank-group]").forEach(button => {
    button.addEventListener("click", () => choose(button.dataset.bankGroup.split(",")));
  });
  document.querySelectorAll("[data-bank-original]").forEach(button => {
    button.addEventListener("click", () => {
      const option = [...document.getElementById("bank-originals").options]
        .find(candidate => candidate.dataset.key === button.dataset.bankOriginal);
      if (!option) return;
      choose([button.dataset.bankBooking]);
      originalSearch.value = option.value;
      originalSearch.dispatchEvent(new Event("input"));
      document.getElementById("bank-bulk-classification").value = "";
      document.getElementById("bank-bulk-classification").focus();
    });
  });
})();
