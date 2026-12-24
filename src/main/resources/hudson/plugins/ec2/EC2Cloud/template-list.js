// Reorders the templates by their drag handles, as on the list of clouds
document.addEventListener("DOMContentLoaded", () => {
  const templates = document.querySelector(".ec2-templates.with-drag-drop");
  if (!templates) {
    return;
  }
  window.registerSortableDragDrop(templates, () => {
    document
      .querySelectorAll(".jenkins-bottom-app-bar__shadow, #bottom-sticker")
      .forEach((element) => element.classList.remove("jenkins-hidden"));
  });
});
