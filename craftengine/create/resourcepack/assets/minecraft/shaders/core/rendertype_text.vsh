#version 330

/* (documentation moved to Kotlin sources; shader source must stay pure ASCII) */



#moj_import <minecraft:fog.glsl>
#moj_import <minecraft:dynamictransforms.glsl>
#moj_import <minecraft:projection.glsl>

in vec3 Position;
in vec4 Color;
in vec2 UV0;
in ivec2 UV2;

uniform sampler2D Sampler2;

out float sphericalVertexDistance;
out float cylindricalVertexDistance;
out vec4 vertexColor;
out vec2 texCoord0;

// ===========================================================================

// ===========================================================================

/* (documentation moved to Kotlin sources; shader source must stay pure ASCII) */
const int HEIGHT_BIT = 13;

/* (documentation moved to Kotlin sources; shader source must stay pure ASCII) */
const int MAX_BIT = 10;

/* (documentation moved to Kotlin sources; shader source must stay pure ASCII) */
const int ADD_OFFSET = 4095;

// ===========================================================================

// ===========================================================================

/* (documentation moved to Kotlin sources; shader source must stay pure ASCII) */
const float TARGET_X_OFFSET = 0.0;

/* (documentation moved to Kotlin sources; shader source must stay pure ASCII) */
const float TARGET_Y_RATIO = 0.5;
const float TARGET_Y_OFFSET = -8.0;

/* (documentation moved to Kotlin sources; shader source must stay pure ASCII) */
const float CARRIER_BASELINE_OFFSET = -72.0;

void main() {
    vec3 pos = Position;

    // -----------------------------------------------------------------------

    //





    // -----------------------------------------------------------------------
    if (ProjMat[3].x == -1.0) {




        vec2 ui = ceil(2.0 / vec2(ProjMat[0][0], -ProjMat[1][1]));

        // -------------------------------------------------------------------

        //



        // -------------------------------------------------------------------
        if (pos.y >= ui.y) {
            int bit = int(pos.y) >> HEIGHT_BIT;

            // ---------------------------------------------------------------


            // ---------------------------------------------------------------
            if (((bit >> MAX_BIT) & 1) == 1) {
                int id = bit - (1 << MAX_BIT);




                if (id == 0) {




                    pos.y -= float((bit << HEIGHT_BIT) + ADD_OFFSET);



                    pos.x -= 0.5 * ui.x;
                    pos.x += TARGET_X_OFFSET;



                    pos.y += (ui.y * TARGET_Y_RATIO + TARGET_Y_OFFSET)
                           - (ui.y + CARRIER_BASELINE_OFFSET);



                }
            }
        }
    }



    gl_Position = ProjMat * ModelViewMat * vec4(pos, 1.0);



    sphericalVertexDistance = fog_spherical_distance(pos);
    cylindricalVertexDistance = fog_cylindrical_distance(pos);


    vertexColor = Color * texelFetch(Sampler2, UV2 / 16, 0);
    texCoord0 = UV0;
}
