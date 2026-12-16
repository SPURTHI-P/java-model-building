document.addEventListener("DOMContentLoaded", () => {
  document.querySelectorAll(".mobile-menu").forEach((button) => {
    button.addEventListener("click", () => {
      const expanded = button.getAttribute("aria-expanded") === "true";
      button.setAttribute("aria-expanded", String(!expanded));
      document.querySelector(".landing-links")?.classList.toggle("menu-open", !expanded);
      document.querySelector(".sidebar")?.classList.toggle("sidebar-open", !expanded);
    });
  });

  document.querySelectorAll("form[data-confirm]").forEach((form) => {
    form.addEventListener("submit", (event) => {
      if (!window.confirm(form.dataset.confirm)) {
        event.preventDefault();
      }
    });
  });

  document.querySelectorAll(".stat-value").forEach((value) => {
    const target = Number(value.textContent.trim());
    if (!Number.isFinite(target) || target <= 0) return;
    const start = performance.now();
    const duration = 550;
    const animate = (now) => {
      const progress = Math.min((now - start) / duration, 1);
      value.textContent = String(Math.round(target * (1 - Math.pow(1 - progress, 3))));
      if (progress < 1) requestAnimationFrame(animate);
    };
    requestAnimationFrame(animate);
  });
});
